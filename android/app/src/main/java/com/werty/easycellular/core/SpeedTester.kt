package com.werty.easycellular.core

import android.net.Network
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

enum class Direction { DOWN, UP }

object SpeedConfig {
    const val DOWN_URL = "https://speed.cloudflare.com/__down?bytes="
    const val UP_URL = "https://speed.cloudflare.com/__up"
    const val STREAMS = 4
    const val DOWNLOAD_BUDGET_BYTES = 10_000_000
    const val UPLOAD_BUDGET_BYTES = 2_000_000
    const val MAX_DURATION_MS = 15_000L
    const val GAUGE_MAX = 1500.0
    const val FIVE_G_PLUS_MBPS = 500.0
}

/**
 * Замер пропускной способности через выбранную сеть с общим лимитом трафика на направление.
 */
class ThroughputMeter(private val network: Network?) {

    /** Возвращает (средняя скорость Мбит/с, всего байт). */
    suspend fun measure(direction: Direction, onProgress: (Double) -> Unit): Pair<Double, Long> = coroutineScope {
        val total = AtomicLong(0)
        val connections = ConnectionTracker()
        val budget = if (direction == Direction.DOWN) {
            SpeedConfig.DOWNLOAD_BUDGET_BYTES
        } else {
            SpeedConfig.UPLOAD_BUDGET_BYTES
        }
        val startNs = System.nanoTime()
        val deadline = startNs + SpeedConfig.MAX_DURATION_MS * 1_000_000L

        val workers = List(SpeedConfig.STREAMS) { index ->
            val streamBudget = budget / SpeedConfig.STREAMS +
                if (index < budget % SpeedConfig.STREAMS) 1 else 0
            launch(Dispatchers.IO) {
                try {
                    if (direction == Direction.DOWN) downloadChunk(total, streamBudget, deadline, connections)
                    else uploadChunk(total, streamBudget, deadline, connections)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Сбой потока не должен запускать повторный запрос сверх лимита.
                }
            }
        }

        var lastSampleMs = 0L
        var lastSampleBytes = 0L
        try {
            while (System.nanoTime() < deadline && workers.any { it.isActive }) {
                delay(100)
                val t = (System.nanoTime() - startNs) / 1_000_000
                val b = total.get()
                if (t - lastSampleMs >= 500) {
                    onProgress((b - lastSampleBytes) * 8.0 / (t - lastSampleMs) / 1000.0)
                    lastSampleMs = t
                    lastSampleBytes = b
                }
            }
        } finally {
            workers.forEach { it.cancel() }
            connections.disconnectAll()
        }
        workers.joinAll()

        val endT = (System.nanoTime() - startNs) / 1_000_000
        val endB = total.get()
        val mbps = endB * 8.0 / max(endT, 1L) / 1000.0
        mbps to endB
    }

    private fun open(url: URL, connections: ConnectionTracker): HttpURLConnection {
        val conn = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        conn.useCaches = false
        if (!connections.register(conn)) {
            conn.disconnect()
            throw IOException("Speed test was stopped")
        }
        return conn
    }

    private fun downloadChunk(
        total: AtomicLong,
        byteLimit: Int,
        deadline: Long,
        connections: ConnectionTracker
    ) {
        val conn = open(URL(SpeedConfig.DOWN_URL + byteLimit), connections)
        try {
            conn.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                var received = 0
                while (received < byteLimit && System.nanoTime() < deadline) {
                    val n = input.read(buf, 0, min(buf.size, byteLimit - received))
                    if (n <= 0) break
                    received += n
                    total.addAndGet(n.toLong())
                }
            }
        } finally {
            conn.disconnect()
            connections.remove(conn)
        }
    }

    private fun uploadChunk(
        total: AtomicLong,
        byteLimit: Int,
        deadline: Long,
        connections: ConnectionTracker
    ) {
        val conn = open(URL(SpeedConfig.UP_URL), connections).apply {
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(byteLimit)
            setRequestProperty("Content-Type", "application/octet-stream")
        }
        try {
            conn.outputStream.use { out ->
                val buf = ByteArray(64 * 1024)
                var sent = 0
                while (sent < byteLimit && System.nanoTime() < deadline) {
                    val n = min(buf.size, byteLimit - sent)
                    out.write(buf, 0, n)
                    sent += n
                    total.addAndGet(n.toLong())
                }
            }
            conn.responseCode
        } finally {
            conn.disconnect()
            connections.remove(conn)
        }
    }

    private class ConnectionTracker {
        private val lock = Any()
        private val active = mutableSetOf<HttpURLConnection>()
        private var closed = false

        fun register(connection: HttpURLConnection): Boolean = synchronized(lock) {
            if (closed) false else active.add(connection)
        }

        fun remove(connection: HttpURLConnection) {
            synchronized(lock) { active.remove(connection) }
        }

        fun disconnectAll() {
            val toClose = synchronized(lock) {
                closed = true
                active.toList().also { active.clear() }
            }
            toClose.forEach { it.disconnect() }
        }
    }
}
