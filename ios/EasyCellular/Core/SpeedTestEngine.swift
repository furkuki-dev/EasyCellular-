import Foundation

enum SpeedConfig {
    /// Публичные эндпоинты Cloudflare для замера скорости.
    static let downloadEndpoint = "https://speed.cloudflare.com/__down?bytes="
    static let uploadEndpoint = "https://speed.cloudflare.com/__up"

    static let streams = 4
    static let downloadBudgetBytes = 10_000_000
    static let uploadBudgetBytes = 2_000_000
    static let maxDuration: TimeInterval = 15

    static let gaugeMax: Double = 1500           // шкала спидометра, Мбит/с
    static let fiveGPlusThreshold: Double = 500  // порог 5G+, Мбит/с
}

struct ThroughputResult {
    let mbps: Double
    let bytes: Int64
}

/// Замер пропускной способности несколькими потоками в пределах фиксированного бюджета байтов.
final class ThroughputEngine: NSObject, URLSessionDataDelegate {
    enum Direction {
        case download
        case upload
    }

    private let lock = NSLock()
    private var transferred: Int64 = 0
    private var activeStreams = 0
    private var stopped = false
    private var direction: Direction = .download
    private var session: URLSession?
    private var startedAt: TimeInterval = 0
    private var completedAt: TimeInterval?
    private var streamLaunchesFinished = false
    private let payload = Data(count: SpeedConfig.uploadBudgetBytes / SpeedConfig.streams)
    private let delegateQueue: OperationQueue = {
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 1
        return queue
    }()

    /// Замеряет скорость, не превышая заданный бюджет байтов.
    func measure(_ direction: Direction,
                 onProgress: @escaping (Double) -> Void) async -> ThroughputResult {
        self.direction = direction

        let config = URLSessionConfiguration.ephemeral
        config.httpMaximumConnectionsPerHost = SpeedConfig.streams + 2
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = 15
        let newSession = URLSession(configuration: config, delegate: self, delegateQueue: delegateQueue)

        lock.lock()
        session = newSession
        stopped = false
        activeStreams = 0
        transferred = 0
        startedAt = ProcessInfo.processInfo.systemUptime
        completedAt = nil
        streamLaunchesFinished = false
        lock.unlock()

        for _ in 0..<SpeedConfig.streams {
            startStream()
        }
        lock.lock()
        streamLaunchesFinished = true
        if activeStreams == 0 {
            completedAt = ProcessInfo.processInfo.systemUptime
        }
        lock.unlock()

        while !Task.isCancelled {
            if currentActive() == 0 || currentElapsedTime() >= SpeedConfig.maxDuration { break }
            try? await Task.sleep(nanoseconds: 50_000_000)
            let elapsed = currentElapsedTime()
            let bytes = currentTotal()
            onProgress(Double(bytes) * 8 / elapsed / 1_000_000)
        }

        let elapsed = currentElapsedTime()
        let endBytes = currentTotal()
        shutdown()
        let mbps = Double(endBytes) * 8 / elapsed / 1_000_000
        return ThroughputResult(mbps: max(0, mbps), bytes: endBytes)
    }

    /// Останавливает замер (например, при нажатии «Стоп»).
    func stop() {
        shutdown()
    }

    // MARK: - Потоки

    private func startStream() {
        lock.lock()
        let current = session
        let isStopped = stopped
        lock.unlock()
        guard let current, !isStopped else { return }

        let task: URLSessionTask
        switch direction {
        case .download:
            let bytesPerStream = SpeedConfig.downloadBudgetBytes / SpeedConfig.streams
            guard let url = URL(string: SpeedConfig.downloadEndpoint + String(bytesPerStream)) else { return }
            task = current.dataTask(with: url)
        case .upload:
            guard let url = URL(string: SpeedConfig.uploadEndpoint) else { return }
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            task = current.uploadTask(with: request, from: payload)
        }

        lock.lock()
        activeStreams += 1
        lock.unlock()
        task.resume()
    }

    private func shutdown() {
        lock.lock()
        stopped = true
        let current = session
        session = nil
        lock.unlock()
        current?.invalidateAndCancel()
    }

    // MARK: - Делегат URLSession

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard direction == .download else { return }
        addBytes(Int64(data.count))
    }

    func urlSession(_ session: URLSession,
                    task: URLSessionTask,
                    didSendBodyData bytesSent: Int64,
                    totalBytesSent: Int64,
                    totalBytesExpectedToSend: Int64) {
        guard direction == .upload else { return }
        addBytes(bytesSent)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        activeStreams -= 1
        if streamLaunchesFinished && activeStreams == 0 {
            completedAt = ProcessInfo.processInfo.systemUptime
        }
        lock.unlock()
    }

    // MARK: - Счётчики

    private func addBytes(_ count: Int64) {
        lock.lock()
        transferred += count
        lock.unlock()
    }

    private func currentTotal() -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        return transferred
    }

    private func currentActive() -> Int {
        lock.lock()
        defer { lock.unlock() }
        return activeStreams
    }

    private func currentElapsedTime() -> TimeInterval {
        lock.lock()
        defer { lock.unlock() }
        return max((completedAt ?? ProcessInfo.processInfo.systemUptime) - startedAt, 0.001)
    }
}
