package com.aveharrisan.tgwsproxy.core

import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoRecoveryTest {
    @Test
    fun reconnectsAfterThreeRouteFailuresWithoutResettingStatsOrRepeatingDuringCooldown() =
        withServer { server, port, events ->
            Socket("127.0.0.1", port).use { waiting ->
                waiting.soTimeout = 2_000
                repeat(3) { failRoute(port) }
                assertTrue(events.poll(3, TimeUnit.SECONDS)?.contains(" — 3,") == true)
                assertEquals(-1, waiting.getInputStream().read())
            }
            assertTrue(server.isRunning)
            assertEquals(4, Stats.connectionsTotal.get())
            assertEquals(3, Stats.noRoute.get())

            repeat(3) { failRoute(port) }
            assertNull(events.poll(750, TimeUnit.MILLISECONDS))
            assertEquals(7, Stats.connectionsTotal.get())
        }

    @Test
    fun ignoresSingleFailureAndAnIntervalWithIncomingTraffic() =
        withServer { _, port, events ->
            failRoute(port)
            assertNull(events.poll(750, TimeUnit.MILLISECONDS))
            failRoute(port)
            Stats.bytesDown.addAndGet(4096)
            repeat(2) { failRoute(port) }
            assertNull(events.poll(750, TimeUnit.MILLISECONDS))
        }

    @Test
    fun cancelsPendingRecoveryOnNetworkChange() =
        withServer { server, port, events ->
            repeat(3) { failRoute(port) }
            server.onNetworkChanged("тест")
            assertNull(events.poll(750, TimeUnit.MILLISECONDS))
            repeat(3) { failRoute(port) }
            assertTrue(events.poll(3, TimeUnit.SECONDS) != null)
        }

    private fun withServer(block: (ProxyServer, Int, LinkedBlockingQueue<String>) -> Unit) {
        val port = ServerSocket(0).use { it.localPort }
        val events = LinkedBlockingQueue<String>()
        val config = ProxyConfig(port = port, secret = "0".repeat(32), dcRedirects = emptyMap(),
            poolSize = 0, fallbackCfProxy = false, autoRecovery = true)
        val server = ProxyServer(config, recoveryWindowMs = 500, recoveryCooldownMs = 20_000) { events.add(it) }
        server.start()
        try {
            block(server, port, events)
        } finally {
            server.stop()
        }
    }

    private fun failRoute(port: Int) {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 2_000
            // Корректное рукопожатие для тестового номера, которого нет в списке маршрутов.
            val header = ByteArray(64) { (it + 1).toByte() }
            val key = sha256(header.copyOfRange(8, 40), ByteArray(16))
            val iv = header.copyOfRange(40, 56)
            val pad = AesCtr(key, iv).update(ByteArray(64))
            Obfuscation.putLeInt(header, 56, Proto.PADDED_INTERMEDIATE)
            header[60] = 100
            header[61] = 0
            for (i in 56 until 64) header[i] = (header[i].toInt() xor pad[i].toInt()).toByte()
            socket.getOutputStream().write(header)
            assertEquals(-1, socket.getInputStream().read())
        }
    }
}
