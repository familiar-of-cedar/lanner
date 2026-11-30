package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LateFreeMemoryTest {
    private fun ran(method: String, at: Long, reason: String = FreeMemory.GAME_EXEC) = FreeMemory.Ran(reason, method, at)

    private fun result(method: String = "kill_background+balloon") =
        FreeMemory.Result(FreeMemory.GAME_LATE, method, 616, null, null, null, ms = 3_900)

    private class Fake(
        var psi: List<String?> = listOf("some avg10=0.00 avg60=0.00 avg300=0.00 total=1\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=1\n"),
        var alive: Boolean = true,
        var game: Boolean = true,
        var launchStep: FreeMemory.Ran? = null,
        var freeResult: FreeMemory.Result? = null,
    ) {
        val sleeps = mutableListOf<Long>()
        val events = mutableListOf<Pair<String, Map<String, Any?>>>()
        var frees = 0
        var reads = 0
        fun env() = LateFreeMemory.Env(
            now = { 0L },
            sleep = { sleeps += it },
            psi = { psi[minOf(reads++, psi.size - 1)] },
            sessionAlive = { alive },
            gameRunning = { game },
            launchStep = { launchStep },
            free = { frees++; freeResult },
            record = { event, fields -> events += event to fields },
        )
    }

    private val quiet = "some avg10=1.50 avg60=0.00 avg300=0.00 total=1\n"
    private val busy = "some avg10=12.00 avg60=3.00 avg300=1.00 total=9\n"

    @Test fun theSomeLineOfThePressureFileGivesTheTenSecondAverage() {
        assertEquals(12.0, FreeMemory.parseSomeAvg10(busy)!!, 0.0)
        assertEquals(0.0, FreeMemory.parseSomeAvg10("some avg10=0.00 avg60=0.00 avg300=0.00 total=0\nfull avg10=7.00 avg60=0 avg300=0 total=3")!!, 0.0)
        assertNull(FreeMemory.parseSomeAvg10("full avg10=7.00 avg60=0 avg300=0 total=3"))
        assertNull(FreeMemory.parseSomeAvg10(""))
    }

    @Test fun aQuietOrUnreadablePressureRunsAndABusyOneWaitsUntilTheLastTry() {
        assertEquals(LateFreeMemory.Verdict.RUN, LateFreeMemory.verdict(null, 0))
        assertEquals(LateFreeMemory.Verdict.RUN, LateFreeMemory.verdict(LateFreeMemory.SOME_AVG10_LIMIT, 0))
        assertEquals(LateFreeMemory.Verdict.WAIT, LateFreeMemory.verdict(20.0, 0))
        assertEquals(LateFreeMemory.Verdict.WAIT, LateFreeMemory.verdict(20.0, LateFreeMemory.MAX_TRIES - 2))
        assertEquals(LateFreeMemory.Verdict.SKIP_PRESSURE, LateFreeMemory.verdict(20.0, LateFreeMemory.MAX_TRIES - 1))
    }

    @Test fun theStepIsRefusedWhenAnySwitchIsOffTheEngineIsNotNativeOrTheLaunchAlreadyRanIt() {
        assertNull(LateFreeMemory.refusal(true, true, true, null, 100_000))
        assertNull(LateFreeMemory.refusal(true, true, true, ran("none", 99_000), 100_000))
        assertEquals("off", LateFreeMemory.refusal(true, false, true, null, 0))
        assertEquals("free-memory is off", LateFreeMemory.refusal(false, true, true, null, 0))
        assertEquals("not the native engine", LateFreeMemory.refusal(true, true, false, null, 0))
        assertEquals("the launch ran the step (kill_background+balloon)",
            LateFreeMemory.refusal(true, true, true, ran("kill_background+balloon", 95_000), 100_000))
        assertNull(LateFreeMemory.refusal(true, true, true, ran("kill_background+balloon", 20_000), 100_000))
        assertNull(LateFreeMemory.refusal(true, true, true, ran("kill_background+balloon", 95_000, FreeMemory.SESSION_START), 100_000))
        assertNull(LateFreeMemory.refusal(true, true, true, ran("kill_background+balloon", 95_000, FreeMemory.GAME_LATE), 100_000))
    }

    @Test fun aQuietLaunchWaitsTheSettlingTimeThenRunsTheStepOnceAndRecordsIt() {
        val f = Fake(psi = listOf(quiet), freeResult = result())
        val summary = LateFreeMemory.run(f.env(), 100_000, freeMemoryOn = true, lateOn = true, native = true)
        assertEquals("run: kill_background+balloon", summary)
        assertEquals(listOf(LateFreeMemory.SETTLE_MS), f.sleeps)
        assertEquals(1, f.frees)
        val (event, fields) = f.events.single()
        assertEquals(LateFreeMemory.EVENT, event)
        assertEquals("run", fields["state"])
        assertEquals(1.5, fields["someAvg10"])
        assertEquals(1, fields["tries"])
        assertEquals(3_900L, fields["ms"])
    }

    @Test fun busyPressureWaitsAndRetriesThenRunsWhenItQuietsDown() {
        val f = Fake(psi = listOf(busy, busy, quiet), freeResult = result("kill_background"))
        assertEquals("run: kill_background", LateFreeMemory.run(f.env(), 0, true, true, true))
        assertEquals(listOf(LateFreeMemory.SETTLE_MS, LateFreeMemory.RETRY_MS, LateFreeMemory.RETRY_MS), f.sleeps)
        assertEquals(listOf("waiting", "waiting", "run"), f.events.map { it.second["state"] })
        assertEquals(3, f.events.last().second["tries"])
        assertEquals(1, f.frees)
    }

    @Test fun pressureThatStaysBusyGivesUpWithoutRunning() {
        val f = Fake(psi = listOf(busy), freeResult = result())
        assertEquals("skipped: memory pressure stayed busy", LateFreeMemory.run(f.env(), 0, true, true, true))
        assertEquals(0, f.frees)
        assertEquals("skipped", f.events.last().second["state"])
        assertEquals(LateFreeMemory.MAX_TRIES, f.events.last().second["tries"])
    }

    @Test fun itNeverRunsAfterTheSessionOrTheGameIsGoneOrWhenTheLaunchRanTheStep() {
        val ended = Fake(alive = false)
        assertEquals("skipped: session ended", LateFreeMemory.run(ended.env(), 0, true, true, true))
        val gone = Fake(game = false)
        assertEquals("skipped: game not running", LateFreeMemory.run(gone.env(), 0, true, true, true))
        val already = Fake(launchStep = ran("kill_background+balloon", 1_000))
        assertEquals("skipped: the launch ran the step (kill_background+balloon)", LateFreeMemory.run(already.env(), 5_000, true, true, true))
        val off = Fake()
        assertEquals("skipped: off", LateFreeMemory.run(off.env(), 0, true, false, true))
        for (f in listOf(ended, gone, already, off)) assertEquals(0, f.frees)
    }

    @Test fun aFailedStepIsReportedAsSkipped() {
        val f = Fake(freeResult = null)
        assertEquals("skipped: the step failed", LateFreeMemory.run(f.env(), 0, true, true, true))
        assertEquals(1, f.frees)
    }

    @Test fun theLateBalloonIsSmallerAndShorterThanTheLaunchOne() {
        assertTrue(FreeMemory.Limits.LATE.maxMb < FreeMemory.Limits.LAUNCH.maxMb)
        assertTrue(FreeMemory.Limits.LATE.maxMs < FreeMemory.Limits.LAUNCH.maxMs)
        assertEquals(FreeMemory.MAX_MB, FreeMemory.Limits.LAUNCH.maxMb)
        assertEquals(FreeMemory.MAX_MS, FreeMemory.Limits.LAUNCH.maxMs)
        assertFalse(FreeMemory.GAME_LATE == FreeMemory.GAME_EXEC)
    }
}
