package com.aveharrisan.tgwsproxy.core

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaRouteTest {
    private var time = 0L
    private val route = MediaRoute { time }

    private fun report(outcome: MediaOutcome) = route.finish(assertNotNull(route.begin(2)), outcome)
    private fun pause() = repeat(4) { report(MediaOutcome.EARLY_CLOSE) }

    @Test
    fun isolatesDcAndAllowsOnlyOneRecoveryProbe() {
        repeat(3) { report(MediaOutcome.EARLY_CLOSE) }
        report(MediaOutcome.DATA)
        report(MediaOutcome.OTHER)
        report(MediaOutcome.EARLY_CLOSE)
        assertNull(route.begin(2))
        assertNotNull(route.begin(4))
        time = 29_999
        assertNull(route.begin(2))
        time++
        val probe = assertNotNull(route.begin(2))
        assertTrue(probe.probe)
        assertNull(route.begin(2))
        route.finish(probe, MediaOutcome.DATA)
        assertTrue(!assertNotNull(route.begin(2)).probe)
    }

    @Test
    fun failedProbeKeepsFallbackAndEmptyPoolReleasesProbe() {
        pause()
        time = 30_000
        route.noSocket(assertNotNull(route.begin(2)))
        route.finish(assertNotNull(route.begin(2)), MediaOutcome.OTHER)
        assertNull(route.begin(2))
        time = 60_000
        assertTrue(assertNotNull(route.begin(2)).probe)
    }

    @Test
    fun discardsOldOutcomesWhenNetworkChangesAndAgesOutFailures() {
        repeat(3) { report(MediaOutcome.EARLY_CLOSE) }
        time = 10_001
        report(MediaOutcome.EARLY_CLOSE)
        val old = List(4) { assertNotNull(route.begin(2)) }
        route.reset()
        old.forEach { route.finish(it, MediaOutcome.EARLY_CLOSE) }
        assertNotNull(route.begin(2))
    }
}
