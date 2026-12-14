package com.aveharrisan.tgwsproxy.core

import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertContains
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MediaWebSocketTest {
    @Test
    fun reportsUpstreamEofAfterUpgrade() {
        val log = session(null)
        assertContains(log, "DC2m WS session closed (upstream: EOFException)")
        assertContains(log, "v0.0B (0 pkts)")
        assertContains(log, "[route=WS pool (direct), age=")
    }

    @Test
    fun forwardsMediaAndReportsClientClosing() {
        val log = session(ByteArray(1024) { it.toByte() })
        assertContains(log, "DC2m WS session closed (client: closed)")
        assertContains(log, "v1.0KB (1 pkts)")
        assertContains(log, "[route=WS pool (direct), age=")
    }

    @Test
    fun earlyWebSocketClosesPausePoolAndSuccessfulProbeRecoversIt() {
        var time = 0L
        val route = MediaRoute { time }
        repeat(4) {
            val permit = assertNotNull(route.begin(2))
            session(null) { route.finish(permit, it) }
        }
        assertNull(route.begin(2))
        session(ByteArray(1024), route = "CF:80")
        assertNull(route.begin(2))

        time = 30_000
        val probe = assertNotNull(route.begin(2))
        session(ByteArray(1024)) { route.finish(probe, it) }
        assertNotNull(route.begin(2))
    }

    private fun session(
        payload: ByteArray?,
        route: String = "WS pool (direct)",
        onMediaOutcome: ((MediaOutcome) -> Unit)? = null,
    ): String {
        val executor = Executors.newFixedThreadPool(3)
        val localhost = InetAddress.getLoopbackAddress()
        val messages = mutableListOf<String>()
        val sink = Log.Sink { _, line -> if ("WS session closed" in line) messages += line }
        val level = Log.minLevel
        Log.minLevel = Level.DEBUG
        Log.addSink(sink)
        try {
            ServerSocket(0, 1, localhost).use { upstream ->
                ServerSocket(0, 1, localhost).use { listener ->
                    val remote = executor.submit {
                        upstream.accept().use { socket ->
                            socket.soTimeout = 5000
                            val input = BufferedInputStream(socket.getInputStream())
                            while (!Net.readLine(input).isNullOrEmpty()) { }
                            val out = socket.getOutputStream()
                            out.write("HTTP/1.1 101 Switching Protocols\r\n\r\n".toByteArray())
                            out.flush()
                            val relayFrame = RawWebSocket.buildFrame(2, ByteArray(64), 0, 64, mask = true)
                            for (ignored in relayFrame) check(input.read() >= 0)
                            if (payload != null) {
                                out.write(RawWebSocket.buildFrame(2, payload, 0, payload.size, mask = false))
                                out.flush()
                                while (input.read() >= 0) { }
                            }
                        }
                    }
                    val bridge = executor.submit {
                        val config = { ProxyConfig() }
                        val key = ByteArray(32)
                        val iv = ByteArray(16)
                        val crypto = CryptoCtx(AesCtr(key, iv), AesCtr(key, iv), AesCtr(key, iv), AesCtr(key, iv))
                        val ws = RawWebSocket.upgrade(Socket(localhost, upstream.localPort), "localhost", 5000, "/", false)
                        listener.accept().use { socket ->
                            val client = ClientConn(socket, socket.getInputStream(), socket.getOutputStream())
                            Bridge(config, CfWorkerPool(config, executor)).bridgeWs(
                                client, ws, "test", crypto, 2, true, null,
                                if (route == "CF:80") route else "$route, age=${ws.ageMillis}ms",
                                ByteArray(64), onMediaOutcome,
                            )
                        }
                    }
                    Socket(localhost, listener.localPort).use { client ->
                        client.soTimeout = 5000
                        assertContentEquals(payload ?: ByteArray(0), client.getInputStream().readNBytes(payload?.size ?: 1))
                    }
                    bridge.get(5, TimeUnit.SECONDS)
                    remote.get(5, TimeUnit.SECONDS)
                }
            }
        } finally {
            Log.removeSink(sink)
            Log.minLevel = level
            executor.shutdownNow()
        }
        return messages.single()
    }
}
