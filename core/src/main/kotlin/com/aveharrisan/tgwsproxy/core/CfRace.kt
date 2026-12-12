package com.aveharrisan.tgwsproxy.core

import java.net.Socket
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Подключение к общим доменам CF-прокси «наперегонки»: первый домен сразу, следующий — если первый
 * не ответил за [STAGGER_MS], и так до [PARALLEL] одновременно. Побеждает первый ответивший, остальные
 * закрываются. Раньше домены пробовались строго по очереди, и каждый отказ (503 у перегруженных
 * доменов) задерживал соединение Telegram на секунды — Telegram «тупил» при входе в канал.
 */
object CfRace {
    const val STAGGER_MS = 800L
    const val PARALLEL = 3
    private const val TOTAL_BUDGET_MS = 15_000L

    private val exec = Executors.newCachedThreadPool { r ->
        Thread(r, "cf-race").apply {
            isDaemon = true
            setUncaughtExceptionHandler { t, e -> Log.e("Ошибка в потоке ${t.name}", e) }
        }
    }

    internal class Attempt {
        private var socket: Socket? = null
        @Volatile private var cancelled = false

        @Synchronized fun track(value: Socket) {
            if (cancelled) throw CancellationException()
            socket = value
        }

        @Synchronized fun cancel() {
            cancelled = true
            runCatching { socket?.close() }
            socket = null
        }
    }

    fun <T : AutoCloseable> connect(candidates: List<String>, budgetMs: Long = TOTAL_BUDGET_MS, attempt: (String) -> T): Pair<String, T>? =
        connect(candidates, budgetMs, { false }) { domain, _ -> attempt(domain) }

    internal fun <T : AutoCloseable> connect(
        candidates: List<String>, budgetMs: Long = TOTAL_BUDGET_MS,
        clientClosed: () -> Boolean, attempt: (String, Attempt) -> T,
    ): Pair<String, T>? {
        val cs = ExecutorCompletionService<Pair<String, T>>(exec)
        val running = LinkedHashMap<Future<Pair<String, T>>, Attempt>()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        val gate = Any()
        var finished = false
        val produced = ArrayList<Pair<String, T>>()
        var next = 0
        var inFlight = 0
        var nextLaunchAt = 0L

        fun checkClient() {
            if (clientClosed()) throw CancellationException("Клиент отключился")
        }

        fun launch() {
            checkClient()
            val domain = candidates[next++]
            val active = Attempt()
            val future = cs.submit {
                try {
                    val result = attempt(domain, active)
                    synchronized(gate) {
                        if (finished) {
                            runCatching { result.close() }
                            throw CancellationException()
                        }
                        Balancer.reportSuccess(domain)
                        (domain to result).also { produced += it }
                    }
                } catch (e: Exception) {
                    synchronized(gate) {
                        if (finished || e is InterruptedException || e is CancellationException ||
                            Thread.currentThread().isInterrupted) throw e
                        Balancer.reportFailure(domain)
                        Log.d("CF-прокси ${DomainCensor.apply(domain)} не ответил: ${e.javaClass.simpleName}: ${e.message}")
                    }
                    throw e
                }
            }
            running[future] = active
            inFlight++
            nextLaunchAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STAGGER_MS)
        }

        var winner: Pair<String, T>? = null
        var winnerFuture: Future<Pair<String, T>>? = null
        try {
            if (candidates.isEmpty()) return null
            launch()
            while (inFlight > 0) {
                checkClient()
                val now = System.nanoTime()
                if (now >= deadline) break
                val canLaunch = next < candidates.size && inFlight < PARALLEL
                if (canLaunch && now >= nextLaunchAt) {
                    launch()
                    continue
                }
                val nextEvent = if (canLaunch) minOf(nextLaunchAt, deadline) else deadline
                val future = cs.poll(minOf(nextEvent - now, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
                    ?: continue
                inFlight--
                val result = runCatching { future.get() }.getOrNull()
                checkClient()
                if (result != null) {
                    winner = result
                    winnerFuture = future
                    break
                }
                if (next < candidates.size) launch()
            }
        } finally {
            val losers = synchronized(gate) {
                finished = true
                produced.filter { it !== winner }
            }
            running.forEach { (future, active) ->
                if (future !== winnerFuture) {
                    active.cancel()
                    future.cancel(true)
                }
            }
            losers.forEach { runCatching { it.second.close() } }
        }
        checkClientAfterRace(clientClosed, winner)
        return winner
    }

    private fun <T : AutoCloseable> checkClientAfterRace(clientClosed: () -> Boolean, winner: Pair<String, T>?) {
        if (clientClosed()) {
            runCatching { winner?.second?.close() }
            throw CancellationException("Клиент отключился")
        }
    }
}
