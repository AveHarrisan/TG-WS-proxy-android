package com.aveharrisan.tgwsproxy.core

import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CfPortTest {
    private val config = ProxyConfig(cfAutoPort = true)
    private val host = "kws2.example.com"

    @Test
    fun remembersPlainPortAfterTlsTimesOut() {
        var now = 0L
        val ports = CfPort { now }
        val tried = mutableListOf<Boolean>()
        val dial = { secure: Boolean, timeout: Int ->
            assertEquals(3000, timeout)
            tried += secure
            if (secure) throw SocketTimeoutException()
            80
        }
        assertEquals(80, ports.connect(host, config, dial))
        assertEquals(80, ports.connect(host, config, dial))
        now += TimeUnit.SECONDS.toNanos(30)
        assertEquals(80, ports.connect(host, config, dial))
        assertEquals(80, CfPort { now }.connect(host, config, dial))
        assertEquals(listOf(true, false, false, true, false, true, false), tried)
    }

    @Test
    fun tlsSuccessAndManualModesUseOnePort() {
        val ports = CfPort()
        val tried = mutableListOf<Pair<Boolean, Int>>()
        val dial = { secure: Boolean, timeout: Int -> tried.add(secure to timeout) }
        ports.connect(host, config, dial)
        ports.connect(host, config.copy(disableSecure = true), dial)
        ports.connect(host, config.copy(cfAutoPort = false), dial)
        assertEquals(listOf(true to 3000, false to 6000, true to 6000), tried)
    }

    @Test
    fun dnsAndCertificateErrorsDoNotSwitchPorts() {
        val tried = mutableListOf<Boolean>()
        assertFailsWith<UnknownHostException> {
            CfPort().connect(host, config) { secure, _ -> tried += secure; throw UnknownHostException() }
        }
        assertFailsWith<SSLHandshakeException> {
            CfPort().connect(host, config) { secure, _ -> tried += secure; throw SSLHandshakeException("test") }
        }
        assertEquals(listOf(true, true), tried)
    }
}
