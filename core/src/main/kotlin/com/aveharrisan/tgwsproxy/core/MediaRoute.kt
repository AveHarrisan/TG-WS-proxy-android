package com.aveharrisan.tgwsproxy.core

import java.util.concurrent.TimeUnit

internal enum class MediaOutcome { DATA, EARLY_CLOSE, OTHER }

/** Временно отдаёт медиа одного датацентра запасному маршруту. */
internal class MediaRoute(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    internal class State {
        val recent = ArrayDeque<Pair<Long, MediaOutcome>>()
        var retryAt: Long? = null
        var probing = false
        var epoch = 0
    }

    internal class Permit(val dc: Int, val state: State, val epoch: Int, val probe: Boolean)

    private val states = mutableMapOf<Int, State>()

    @Synchronized
    fun begin(dc: Int): Permit? {
        val state = states.getOrPut(dc) { State() }
        val retryAt = state.retryAt
        if (retryAt == null) return Permit(dc, state, state.epoch, false)
        if (now() < retryAt || state.probing) return null
        state.probing = true
        return Permit(dc, state, state.epoch, true)
    }

    @Synchronized
    fun noSocket(permit: Permit) {
        if (permit.probe && isCurrent(permit)) permit.state.probing = false
    }

    @Synchronized
    fun finish(permit: Permit, outcome: MediaOutcome) {
        if (!isCurrent(permit)) return
        val state = permit.state
        val time = now()
        if (permit.probe) {
            state.probing = false
            state.epoch++
            if (outcome == MediaOutcome.DATA) {
                state.retryAt = null
                Log.i("Медиа DC${permit.dc}: пул снова передаёт данные")
            } else {
                state.retryAt = time + PAUSE_MS
                Log.i("Медиа DC${permit.dc}: продолжаю через запасной маршрут")
            }
            return
        }
        if (outcome == MediaOutcome.OTHER) return
        while (state.recent.isNotEmpty() && time - state.recent.first().first > WINDOW_MS) state.recent.removeFirst()
        if (state.recent.size == SAMPLE_SIZE) state.recent.removeFirst()
        state.recent.addLast(time to outcome)
        if (outcome == MediaOutcome.EARLY_CLOSE && state.recent.count { it.second == MediaOutcome.EARLY_CLOSE } >= FAILURES) {
            state.recent.clear()
            state.retryAt = time + PAUSE_MS
            state.epoch++
            Log.i("Медиа DC${permit.dc}: частые ранние обрывы пула, запасной маршрут на ${TimeUnit.MILLISECONDS.toSeconds(PAUSE_MS)} с")
        }
    }

    @Synchronized
    fun reset() = states.clear()

    private fun isCurrent(permit: Permit) =
        states[permit.dc] === permit.state && permit.epoch == permit.state.epoch

    private companion object {
        const val WINDOW_MS = 10_000L
        const val PAUSE_MS = 30_000L
        const val SAMPLE_SIZE = 6
        const val FAILURES = 4
    }
}
