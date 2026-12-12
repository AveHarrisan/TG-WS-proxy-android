package com.aveharrisan.tgwsproxy.core

import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class CfPort(private val now: () -> Long = System::nanoTime) {
    private val plainUntil = ConcurrentHashMap<String, Long>()

    fun <T> connect(host: String, config: ProxyConfig, dial: (secure: Boolean, timeoutMs: Int) -> T): T {
        if (config.disableSecure || !config.cfAutoPort) return dial(!config.disableSecure, 6000)
        val until = plainUntil[host]
        if (until != null) {
            if (now() < until) return dial(false, AUTO_TIMEOUT_MS)
            plainUntil.remove(host, until)
        }
        return try {
            dial(true, AUTO_TIMEOUT_MS)
        } catch (_: SocketTimeoutException) {
            dial(false, AUTO_TIMEOUT_MS).also {
                plainUntil[host] = now() + TimeUnit.SECONDS.toNanos(30)
            }
        }
    }

    fun webSocket(host: String, config: ProxyConfig, track: (Socket) -> Unit = {}): Connection =
        connect(host, config) { secure, timeout ->
            val ws = if (timeout == AUTO_TIMEOUT_MS) {
                dialWithDeadline(host, secure, track)
            } else {
                RawWebSocket.connect(host, host, timeout, secure = secure, onSocket = track)
            }
            Connection(ws, if (secure) 443 else 80)
        }

    private fun dialWithDeadline(host: String, secure: Boolean, track: (Socket) -> Unit): RawWebSocket {
        val done = AtomicBoolean()
        var timer: java.util.concurrent.ScheduledFuture<*>? = null
        try {
            val ws = RawWebSocket.connect(host, host, AUTO_TIMEOUT_MS, secure = secure, onSocket = { socket ->
                track(socket)
                timer = deadlines.schedule({
                    if (done.compareAndSet(false, true)) runCatching { socket.close() }
                }, AUTO_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            })
            if (!done.compareAndSet(false, true)) {
                ws.close()
                throw SocketTimeoutException("CF WebSocket: тайм-аут")
            }
            return ws
        } catch (e: Exception) {
            if (!done.compareAndSet(false, true) && e !is SocketTimeoutException) {
                throw SocketTimeoutException("CF WebSocket: тайм-аут").apply { initCause(e) }
            }
            throw e
        } finally {
            timer?.cancel(false)
        }
    }

    class Connection(val ws: RawWebSocket, val port: Int) : AutoCloseable {
        override fun close() = ws.close()
    }

    private companion object {
        const val AUTO_TIMEOUT_MS = 3000
        val deadlines = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "cf-dial-timeout").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
