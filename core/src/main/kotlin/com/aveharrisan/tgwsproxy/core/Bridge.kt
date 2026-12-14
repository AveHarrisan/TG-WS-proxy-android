package com.aveharrisan.tgwsproxy.core

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Режет поток MTProto-транспорта на отдельные пакеты, чтобы каждый ушёл своим WS-кадром
 * (сервер Telegram ждёт ровно так).
 */
class MsgSplitter(relayInit: ByteArray, private val proto: Int) {
    private val dec = AesCtr(relayInit.copyOfRange(8, 40), relayInit.copyOfRange(40, 56)).also { it.update(ByteArray(64)) }
    private var cipherBuf = ByteArray(0)
    private var plainBuf = ByteArray(0)
    private var disabled = false

    fun split(chunk: ByteArray): List<ByteArray> {
        if (chunk.isEmpty()) return emptyList()
        if (disabled) return listOf(chunk)
        cipherBuf += chunk
        plainBuf += dec.update(chunk)
        val parts = ArrayList<ByteArray>()
        var offset = 0
        val len = cipherBuf.size
        while (offset < len) {
            val pl = nextPacketLen(offset, len - offset) ?: break
            if (pl <= 0) {
                parts += cipherBuf.copyOfRange(offset, len)
                offset = len
                disabled = true
                break
            }
            parts += cipherBuf.copyOfRange(offset, offset + pl)
            offset += pl
        }
        if (offset > 0) {
            cipherBuf = cipherBuf.copyOfRange(offset, len)
            plainBuf = plainBuf.copyOfRange(offset, len)
        }
        return parts
    }

    fun flush(): List<ByteArray> {
        if (cipherBuf.isEmpty()) return emptyList()
        val tail = cipherBuf
        cipherBuf = ByteArray(0); plainBuf = ByteArray(0)
        return listOf(tail)
    }

    private fun nextPacketLen(off: Int, avail: Int): Int? {
        if (avail <= 0) return null
        return when (proto) {
            Proto.ABRIDGED -> {
                val first = plainBuf[off].toInt() and 0xFF
                val (payload, header) = if (first == 0x7F || first == 0xFF) {
                    if (avail < 4) return null
                    val l = (plainBuf[off + 1].toInt() and 0xFF) or ((plainBuf[off + 2].toInt() and 0xFF) shl 8) or
                        ((plainBuf[off + 3].toInt() and 0xFF) shl 16)
                    l * 4 to 4
                } else (first and 0x7F) * 4 to 1
                if (payload <= 0) return 0
                if (avail < header + payload) null else header + payload
            }
            Proto.INTERMEDIATE, Proto.PADDED_INTERMEDIATE -> {
                if (avail < 4) return null
                val payload = Obfuscation.leInt(plainBuf, off) and 0x7FFFFFFF
                if (payload <= 0) return 0
                if (avail < 4 + payload) null else 4 + payload
            }
            else -> 0
        }
    }
}

/** Сторона клиента (Telegram): обычный сокет или поток внутри фейкового TLS. */
class ClientConn(val socket: Socket, val input: InputStream, val output: OutputStream) {
    fun close() { runCatching { socket.close() } }
}

class Bridge(private val cfg: () -> ProxyConfig, private val cfWorkerPool: CfWorkerPool) {
    private companion object {
        /**
         * От сервера ничего столько времени — соединение считаем мёртвым и закрываем, Telegram откроет новое.
         * Пинг WebSocket не шлём: сервер Telegram на него закрывает соединение (проверено 29.09.2026).
         * Живое соединение Telegram сам держит своими пингами MTProto, так что 2 минуты тишины — это обрыв.
         * Чтобы сеть не рвала простаивающие соединения, есть эксперимент с TCP keepalive ([Net.keepIdleSec]).
         */
        const val IDLE_TIMEOUT_MS = 120_000
    }

    /**
     * Запасной TCP напрямую к датацентру: после отказа пауза 30 с, дальше вдвое дольше до часа, и только одна
     * попытка за раз. Раньше каждое соединение Telegram заново ждало 10 с таймаута к адресу, который
     * у провайдера закрыт (как у Flowseal с 04.10.2026).
     */
    private val tcpFailures = ConcurrentHashMap<String, Int>()
    private val tcpRetryAfter = ConcurrentHashMap<String, Long>()
    private val tcpConnecting = ConcurrentHashMap.newKeySet<String>()

    /** Пустые медиа-соединения через Cloudflare по HTTP/2; null — выключено. */
    @Volatile private var h2: CfH2Pool? = null
    @Volatile private var cfPort = CfPort()

    /** Новый запуск прокси или смена сети: паузы TCP забываем, HTTP/2 открываем заново. */
    fun reset() {
        tcpFailures.clear(); tcpRetryAfter.clear(); tcpConnecting.clear()
        cfPort = CfPort()
        h2?.close()
        h2 = if (cfg().h2Enabled) CfH2Pool() else null
    }

    fun close() {
        h2?.close(); h2 = null
    }

    fun doFallback(clt: ClientConn, relayInit: ByteArray, label: String, dc: Int, isTestDc: Boolean,
                   isMedia: Boolean, ctx: CryptoCtx, splitter: MsgSplitter?, protoTag: Int): Boolean {
        val c = cfg()
        val mediaTag = if (isMedia) " media" else ""
        val dst = (if (isTestDc) Proto.DC_TEST_IPS else Proto.DC_DEFAULT_IPS)[dc]
        val methods = buildList {
            if (c.cfProxyWorkerDomains.isNotEmpty() && dst != null) add("cf_worker")
            if (c.fallbackCfProxy && !isTestDc) add("cf")
            if (dst != null) add("tcp")
        }
        for (m in methods) {
            val ok = when (m) {
                "cf_worker" -> cfWorkerFallback(clt, relayInit, label, ctx, dc, isTestDc, isMedia, dst!!)
                "cf" -> h2Media(clt, label, ctx, dc, isMedia, protoTag) ||
                    cfProxyFallback(clt, relayInit, label, ctx, dc, isMedia, splitter)
                else -> tcpFallback(clt, dst!!, 443, relayInit, label, ctx)
            }
            if (ok) return true
        }
        return false
    }

    private fun cfWorkerFallback(clt: ClientConn, relayInit: ByteArray, label: String, ctx: CryptoCtx,
                                 dc: Int, isTestDc: Boolean, isMedia: Boolean, dst: String): Boolean {
        val mediaTag = if (isMedia) " media" else ""
        val domains = cfg().cfProxyWorkerDomains
        val pooled = if (isTestDc) null else cfWorkerPool.get(dc, dst, domains)
        val ws = if (pooled != null) {
            Log.d("[$label] DC$dc$mediaTag -> CF worker pool hit via ${pooled.second} for $dst")
            pooled.first
        } else {
            Log.d("[$label] DC$dc$mediaTag -> trying CF worker for $dst")
            cfWorkerPool.connectOne(domains, dst, dc, timeoutMs = 10_000)?.first ?: return false
        }
        Stats.connectionsCfProxy.incrementAndGet()
        val route = if (pooled == null) "CF Worker" else "CF Worker pool, age=${ws.ageMillis}ms"
        bridgeWs(clt, ws, label, ctx, dc, isMedia, null, route, relayInit)
        return true
    }

    private fun cfProxyFallback(clt: ClientConn, relayInit: ByteArray, label: String, ctx: CryptoCtx,
                                dc: Int, isMedia: Boolean, splitter: MsgSplitter?): Boolean {
        val mediaTag = if (isMedia) " media" else ""
        Log.d("[$label] DC$dc$mediaTag -> trying CF proxy")
        val config = cfg()
        val ports = cfPort
        val won = Net.watchPeer(clt.socket).use { peer ->
            CfRace.connect(Balancer.domainsForDc(dc),
                clientClosed = { clt.socket.isClosed || peer?.disconnected() == true },
            ) { base, attempt ->
                ports.webSocket("kws$dc.$base", config, attempt::track)
            }
        }
        if (won == null) {
            Stats.cfFailures.incrementAndGet()
            Log.w("[$label] DC$dc$mediaTag CF-прокси: ни один домен не ответил")
            return false
        }
        val (chosen, connection) = won
        val ws = connection.ws
        Log.d("[$label] DC$dc$mediaTag CF-прокси: порт ${connection.port}")
        if (Balancer.updateDomainForDc(dc, chosen)) Log.i("[$label] DC$dc$mediaTag CF-прокси: активный домен сменён на ${DomainCensor.apply(chosen)}")
        Stats.connectionsCfProxy.incrementAndGet()
        connection.use {
            bridgeWs(clt, ws, label, ctx, dc, isMedia, splitter, "CF:${connection.port}", relayInit)
        }
        return true
    }

    /** Медиа через общее HTTP/2-соединение к Cloudflare (у Flowseal с 04.10.2026). false — не вышло, дальше WS. */
    private fun h2Media(clt: ClientConn, label: String, ctx: CryptoCtx, dc: Int, isMedia: Boolean, protoTag: Int): Boolean {
        val pool = h2 ?: return false
        if (!isMedia) return false
        val channel = pool.open(dc, label) ?: return false
        Stats.connectionsH2.incrementAndGet()
        Stats.connectionsCfProxy.incrementAndGet()
        CfH2.bridge(clt, channel, ctx, protoTag)
        return true
    }

    private fun tcpFallback(clt: ClientConn, dst: String, port: Int, relayInit: ByteArray, label: String, ctx: CryptoCtx): Boolean {
        val key = "$dst:$port"
        if (System.nanoTime() < (tcpRetryAfter[key] ?: Long.MIN_VALUE) || !tcpConnecting.add(key)) {
            Log.d("[$label] TCP fallback to $key пропущен (пауза после отказа или уже подключаемся)")
            return false
        }
        val remote = try {
            Log.d("[$label] TCP fallback to $key")
            Socket().also { Net.tune(it); it.connect(InetSocketAddress(dst, port), 10_000); Net.keepAlive(it) }
        } catch (e: Exception) {
            val failures = (tcpFailures[key] ?: 0) + 1
            tcpFailures[key] = failures
            val delaySec = minOf(30L shl minOf(failures - 1, 7), 3600L)
            tcpRetryAfter[key] = System.nanoTime() + delaySec * 1_000_000_000L
            Log.w("[$label] TCP fallback to $key failed: $e; следующая попытка через ${delaySec}s")
            return false
        } finally {
            tcpConnecting.remove(key)
        }
        tcpFailures.remove(key); tcpRetryAfter.remove(key)
        Stats.connectionsTcpFallback.incrementAndGet()
        val rOut = remote.getOutputStream()
        rOut.write(relayInit); rOut.flush()
        val rIn = remote.getInputStream()
        val up = Thread({
            pump(clt.input, rOut, true, ctx)
            runCatching { remote.close() }; clt.close()
        }, "tcp-up-$label")
        up.isDaemon = true
        up.start()
        pump(rIn, clt.output, false, ctx)
        runCatching { remote.close() }; clt.close()
        up.join(1000)
        return true
    }

    private fun pump(src: InputStream, dst: OutputStream, isUp: Boolean, ctx: CryptoCtx) {
        val buf = ByteArray(65536)
        try {
            while (true) {
                val n = src.read(buf)
                if (n < 0) break
                if (n == 0) continue
                if (isUp) {
                    Stats.bytesUp.addAndGet(n.toLong())
                    ctx.cltDec.updateInPlace(buf, 0, n); ctx.tgEnc.updateInPlace(buf, 0, n)
                } else {
                    Stats.bytesDown.addAndGet(n.toLong())
                    ctx.tgDec.updateInPlace(buf, 0, n); ctx.cltEnc.updateInPlace(buf, 0, n)
                }
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: Exception) {
        }
    }

    /** Клиент (TCP) <-> Telegram (WS) с перешифровкой в обе стороны. */
    internal fun bridgeWs(
        clt: ClientConn, ws: RawWebSocket, label: String, ctx: CryptoCtx,
        dc: Int, isMedia: Boolean, splitter: MsgSplitter?, route: String, relayInit: ByteArray,
        onMediaOutcome: ((MediaOutcome) -> Unit)? = null,
    ) {
        val dcTag = "DC$dc${if (isMedia) "m" else ""}"
        val start = System.nanoTime()
        var upBytes = 0L; var downBytes = 0L; var upPk = 0; var downPk = 0
        val reason = java.util.concurrent.atomic.AtomicReference("normal")

        val up = Thread({
            val buf = ByteArray(65536)
            var side = "client"
            try {
                while (true) {
                    side = "client"
                    val n = clt.input.read(buf)
                    if (n < 0) {
                        reason.compareAndSet("normal", "client: closed")
                        splitter?.flush()?.firstOrNull()?.let { ws.send(it) }
                        break
                    }
                    if (n == 0) continue
                    Stats.bytesUp.addAndGet(n.toLong()); upBytes += n; upPk++
                    ctx.cltDec.updateInPlace(buf, 0, n); ctx.tgEnc.updateInPlace(buf, 0, n)
                    side = "upstream"
                    if (splitter != null) {
                        val parts = splitter.split(buf.copyOf(n))
                        when (parts.size) {
                            0 -> {}
                            1 -> ws.send(parts[0])
                            else -> ws.sendBatch(parts)
                        }
                    } else ws.send(buf, 0, n)
                }
            } catch (e: Exception) {
                reason.compareAndSet("normal", "$side: ${e.javaClass.simpleName}")
            }
            ws.close()
            clt.close()
        }, "ws-up-$label")
        up.isDaemon = true

        // Живость: 2 минуты от сервера ничего — соединение мёртвое (например, после смены сети).
        ws.setReadTimeout(IDLE_TIMEOUT_MS)

        var side = "upstream"
        var mediaOutcomeReported = false
        try {
            ws.send(relayInit)
            up.start()
            while (true) {
                side = "upstream"
                val data = try {
                    ws.recv()
                } catch (_: java.net.SocketTimeoutException) {
                    reason.compareAndSet("normal", "upstream: нет ответа ${IDLE_TIMEOUT_MS / 1000} с")
                    break
                }
                if (data == null) {
                    reason.compareAndSet("normal", "upstream: ws_close")
                    break
                }
                Stats.bytesDown.addAndGet(data.size.toLong()); downBytes += data.size; downPk++
                ctx.tgDec.updateInPlace(data, 0, data.size); ctx.cltEnc.updateInPlace(data, 0, data.size)
                side = "client"
                clt.output.write(data)
                clt.output.flush()
                if (onMediaOutcome != null && !mediaOutcomeReported && downBytes >= 1024) {
                    mediaOutcomeReported = true
                    onMediaOutcome(MediaOutcome.DATA)
                }
            }
        } catch (e: Exception) {
            reason.compareAndSet("normal", "$side: ${e.javaClass.simpleName}")
        } finally {
            ws.close()
            clt.close()
            up.join(1000)
            val elapsed = (System.nanoTime() - start) / 1e9
            if (onMediaOutcome != null && !mediaOutcomeReported) {
                val earlyClose = elapsed <= 0.2 && downBytes <= 200 &&
                    (reason.get() == "upstream: EOFException" || reason.get() == "upstream: ws_close")
                onMediaOutcome(if (earlyClose) MediaOutcome.EARLY_CLOSE else MediaOutcome.OTHER)
            }
            Log.d("[$label] $dcTag WS session closed (${reason.get()}): ^${humanBytes(upBytes)} ($upPk pkts) " +
                "v${humanBytes(downBytes)} ($downPk pkts) in ${"%.1f".format(elapsed)}s" +
                if (isMedia) " [route=$route]" else "")
        }
    }
}
