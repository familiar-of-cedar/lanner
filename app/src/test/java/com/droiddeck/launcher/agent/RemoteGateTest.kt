package com.droiddeck.launcher.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The remote-control "may act now" table (Cedar, 2026-11-29). */
class RemoteGateTest {
    private val acting = listOf("input", "start", "stop", "launch", "wake", "hide", "autotest")
    private val readOnly = listOf("ping", "state", "screenshot", "ui", "prefs", "logs", "layout")

    /** Screen on, unlocked, another app in front, touched just now, nothing playing, full battery. */
    private val inUse = RemoteGate.Signals(screenOn = true, locked = false, lannerInFront = false, idleMs = 1_000,
        videoPlaying = false, audioPlaying = false, proximityNear = false, battery = 80, audibleSession = false)
    private val idle = inUse.copy(idleMs = RemoteGate.IDLE_MS)
    private val off = inUse.copy(screenOn = false, locked = true, idleMs = 1_000, proximityNear = null)

    private fun d(s: RemoteGate.Signals, m: String = "start") = RemoteGate.decide(m, s)
    private fun yes(s: RemoteGate.Signals, quiet: Boolean, m: String = "start") = d(s, m).let {
        assertTrue("$m should run: ${it.reason}", it.allowed); assertEquals("quiet for $m: ${it.reason}", quiet, it.quiet) }
    private fun no(s: RemoteGate.Signals, why: String, m: String = "start") = d(s, m).let {
        assertFalse("$m should be refused", it.allowed); assertTrue("reason '${it.reason}' should say '$why'", it.reason.contains(why)) }

    @Test fun readOnlyCommandsAlwaysRun() {
        for (m in readOnly) yes(inUse.copy(videoPlaying = true, audioPlaying = true, battery = 5), quiet = false, m = m)
    }

    @Test fun inUseWithAnotherAppIsRefusedWithHowLongAgo() {
        for (m in acting) no(inUse, "touched 1 s ago", m)
        no(inUse.copy(idleMs = RemoteGate.IDLE_MS - 1), "touched 119 s ago")
    }

    @Test fun unknownIdleTimeShutsTheIdlePath() = no(inUse.copy(idleMs = null), "idle time is unknown")

    @Test fun lannerInFrontRunsAsBefore() {
        for (m in acting) yes(inUse.copy(lannerInFront = true), quiet = false, m = m)
        // the person is in Lanner: no battery check, quiet only if audio plays
        yes(inUse.copy(lannerInFront = true, battery = 5, audioPlaying = true, audibleSession = true), quiet = true)
    }

    @Test fun lockedWithScreenOnRunsAsBefore() = yes(inUse.copy(locked = true), quiet = false)

    @Test fun twoMinutesIdleRuns() {
        for (m in acting) yes(idle, quiet = false, m = m)
        assertEquals("idle 120 s", d(idle).reason)
    }

    @Test fun videoBlocksTheIdlePathAndTheLockScreen() {
        no(idle.copy(videoPlaying = true, audioPlaying = true), "video playing")
        no(inUse.copy(locked = true, videoPlaying = true, audioPlaying = true), "video playing")
    }

    @Test fun screenOffIsThePocketNeedsBatteryAndIsQuiet() {
        yes(off, quiet = true)
        no(off.copy(battery = 30), "battery 30 % (needs > 30 %)")
        yes(off.copy(battery = 31), quiet = true)
        no(off.copy(battery = -1), "battery unknown")
        // media with the screen off is audio, not video
        yes(off.copy(videoPlaying = true, audioPlaying = true), quiet = true)
    }

    @Test fun proximityNearIsThePocket() {
        yes(idle.copy(proximityNear = true), quiet = true)
        no(idle.copy(proximityNear = true, battery = 20), "in pocket: battery 20 %")
        yes(idle.copy(proximityNear = null), quiet = false)
    }

    @Test fun audioPlayingNeedsBatteryAndIsQuiet() {
        yes(idle.copy(audioPlaying = true), quiet = true)
        no(idle.copy(audioPlaying = true, battery = 25), "audio playing: battery 25 %")
        yes(inUse.copy(locked = true, audioPlaying = true), quiet = true)
    }

    @Test fun quietRefusesARunningSessionWithSoundExceptStop() {
        for (m in acting - "stop") no(off.copy(audibleSession = true), "session with sound", m)
        yes(off.copy(audibleSession = true), quiet = true, m = "stop")
        // not quiet conditions: a session with sound is fine
        yes(idle.copy(audibleSession = true), quiet = false)
    }

    @Test fun quietRequestGoesStale() {
        assertTrue(RemoteQuiet.fresh(1_000, 1_000 + 120_000))
        assertFalse(RemoteQuiet.fresh(1_000, 1_000 + 120_001))
        assertFalse(RemoteQuiet.fresh(0, 5_000))
    }
}
