package com.droiddeck.launcher.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LabAgentTest {
    private val min = 60_000L
    private fun sig(now: Long = 100 * min, on: Boolean = false, locked: Boolean = true, charging: Boolean = true,
                    offSince: Long? = 0L, motion: Long = 0L) = LabDown.Signals(now, on, locked, charging, offSince, motion)

    @Test
    fun downOnlyWhenAllHold() {
        assertNull(LabDown.notDownReason(sig()))
        assertEquals("screen on", LabDown.notDownReason(sig(on = true, offSince = null)))
        assertEquals("unlocked", LabDown.notDownReason(sig(locked = false)))
        assertEquals("not charging", LabDown.notDownReason(sig(charging = false)))
        assertEquals("used in the last 5 min", LabDown.notDownReason(sig(offSince = 100 * min - 4 * min)))
        assertEquals("used in the last 5 min", LabDown.notDownReason(sig(offSince = null)))
        assertEquals("moved in the last 2 min", LabDown.notDownReason(sig(motion = 100 * min - 1 * min)))
        assertNull(LabDown.notDownReason(sig(offSince = 95 * min, motion = 98 * min)))
    }

    @Test
    fun motionIsAnAxisChange() {
        assertFalse(LabDown.moved(null, floatArrayOf(0f, 0f, 9.8f)))
        assertFalse(LabDown.moved(floatArrayOf(0f, 0f, 9.8f), floatArrayOf(0.1f, -0.1f, 9.75f)))
        assertTrue(LabDown.moved(floatArrayOf(0f, 0f, 9.8f), floatArrayOf(2f, 0f, 9.6f)))
    }

    @Test
    fun guardSkipsLowAndWarmAndStopsHot() {
        assertNull(LabGuard.skipReason(80, 30.0, 0))
        assertNotNull(LabGuard.skipReason(49, 30.0, 0))
        assertNotNull(LabGuard.skipReason(80, 38.5, 0))
        assertNotNull(LabGuard.skipReason(80, 30.0, 2))
        assertNull(LabGuard.stopReason(39.0, 1))
        assertNotNull(LabGuard.stopReason(41.0, 0))
        assertNotNull(LabGuard.stopReason(30.0, 3))
    }

    @Test
    fun refusesGpuOldApkWrongBranchAndUnbuiltKinds() {
        fun job(s: String) = JSONObject(s)
        assertNull(LabAgent.refuse(job("""{"kind":"noop"}"""), 19))
        assertNull(LabAgent.refuse(job("""{"kind":"cpu","apk_min_version":19}"""), 19))
        assertTrue(LabAgent.refuse(job("""{"kind":"gpu"}"""), 19)!!.contains("not allowed"))
        assertEquals("apk too old", LabAgent.refuse(job("""{"kind":"noop","apk_min_version":135}"""), 19))
        assertTrue(LabAgent.refuse(job("""{"kind":"screen"}"""), 19)!!.contains("Steam branch"))
        assertTrue(LabAgent.refuse(job("""{"kind":"screen","params":{"steam_branch":"public-beta","desktop_branch":"public"}}"""), 19)!!
            .contains("Steam branch"))
        assertTrue(LabAgent.refuse(job("""{"kind":"screen","params":{"steam_branch":"public-beta","desktop_branch":"public-beta"}}"""), 19)!!
            .contains("no in-app runner"))
    }

    /** Fake lab server: hands out queued jobs, records everything. */
    private class FakeApi(vararg jobs: String) : LabAgent.Api {
        val queue = ArrayDeque(jobs.toList())
        val states = mutableListOf<JSONObject>()
        val done = mutableMapOf<String, JSONObject>()
        val artifacts = mutableMapOf<String, ByteArray>()
        var nexts = 0
        override fun next(waitS: Int): Pair<Int, String?> { nexts++; return queue.removeFirstOrNull()?.let { 200 to it } ?: (204 to null) }
        override fun state(body: JSONObject): Int { states += body; return 204 }
        override fun artifact(id: String, relpath: String, bytes: ByteArray): Int { artifacts["$id/$relpath"] = bytes; return 204 }
        override fun done(id: String, body: JSONObject): Int { done[id] = body; return 204 }
    }

    private class FakeProbe : LabAgent.Probe {
        var now = 0L
        var down: String? = null
        var battery = 90
        var temp = 30.0
        var interrupt: String? = null
        /** Called on every clock read, so a test can change the phone mid-job. */
        var onTick: (Long) -> Unit = {}
        override fun notDown() = down
        override fun battery() = battery
        override fun tempC() = temp
        override fun thermalStatus() = 0
        override fun nowMs(): Long { onTick(now); return now }
        override fun interrupted() = interrupt
    }

    private fun run(api: FakeApi, probe: FakeProbe) =
        LabAgent.turn(api, probe, 19, "test", { ms -> probe.now += ms })

    @Test
    fun noJobWhenNotDownOrLowBattery() {
        val api = FakeApi("""{"id":"j1","kind":"noop"}""")
        val probe = FakeProbe().apply { down = "screen on" }
        assertEquals("waiting: screen on" to false, run(api, probe))
        probe.down = null; probe.battery = 40
        assertFalse(run(api, probe).second)
        assertEquals(0, api.nexts)
    }

    @Test
    fun claimsRunsAndReportsANoopJob() {
        val api = FakeApi("""{"id":"j1","kind":"noop","params":{"seconds":2},"attempt":1}""")
        val probe = FakeProbe()
        val (line, handled) = run(api, probe)
        assertTrue(handled)
        assertEquals("job j1 (noop) ok", line)
        assertEquals("ok", api.done["j1"]!!.getString("status"))
        assertEquals("down", api.states.first().getString("state"))
        assertTrue(api.states.any { it.optString("state") == "running" && it.optString("job") == "j1" })
        assertEquals(2_000L, probe.now)
        assertEquals("down, no job" to false, run(api, probe))
    }

    @Test
    fun pickUpLetsTheBenchFinishThenReportsWoundDown() {
        val api = FakeApi("""{"id":"j2","kind":"noop","params":{"seconds":60}}""")
        val probe = FakeProbe()
        probe.onTick = { t -> if (t >= 10_000L && probe.interrupt == null) probe.interrupt = "unlock" }
        val (line, _) = run(api, probe)
        assertTrue(line, line.startsWith("job j2 (noop) ok (wound down after unlock"))
        val d = api.done["j2"]!!
        assertEquals("ok", d.getString("status"))
        assertEquals(60_000L, probe.now) // the bench ran to its end
        val wd = d.getJSONObject("summary").getJSONObject("wind_down")
        assertEquals("unlock", wd.getString("why"))
        assertFalse(wd.getBoolean("step_cut"))
        assertTrue(api.states.any { it.optString("state") == "winding-down" })
        assertEquals("wound-down", api.states.last().getString("state"))
    }

    @Test
    fun longBenchIsCutAtTheWindDownCap() {
        val api = FakeApi("""{"id":"j6","kind":"noop","params":{"seconds":600}}""")
        val probe = FakeProbe()
        probe.onTick = { t -> if (t >= 10_000L && probe.interrupt == null) probe.interrupt = "moved" }
        val (line, _) = run(api, probe)
        assertTrue(line, line.startsWith("job j6 (noop) aborted: user: wind-down cap"))
        assertTrue("cut ${probe.now - 10_000L} ms after the use", probe.now - 10_000L in WindDown.STEP_CAP_MS..WindDown.STEP_CAP_MS + 1_000L)
        assertTrue(api.done["j6"]!!.getJSONObject("summary").getJSONObject("wind_down").getBoolean("step_cut"))
    }

    @Test
    fun lowBatteryOrNotificationStopEndsAJobAtOnce() {
        for (low in listOf(true, false)) {
            val api = FakeApi("""{"id":"j7","kind":"noop","params":{"seconds":600}}""")
            var pressed = false
            val probe = FakeProbe()
            probe.onTick = { t ->
                if (t >= 10_000L && probe.interrupt == null) probe.interrupt = "unlock"
                if (t >= 20_000L) { if (low) probe.battery = 14 else pressed = true }
            }
            val wrapped = object : LabAgent.Probe by probe { override fun stopPressed() = pressed }
            val (line, _) = LabAgent.turn(api, wrapped, 19, "test", { ms -> probe.now += ms })
            assertTrue(line, line.contains("aborted: hard stop"))
            assertTrue("stopped ${probe.now - 20_000L} ms after", probe.now - 20_000L <= 1_000L)
        }
    }

    @Test
    fun usedDuringTheLongPollMeansNoStart() {
        val api = FakeApi("""{"id":"j8","kind":"noop","params":{"seconds":5}}""")
        val probe = FakeProbe()
        val woke = object : LabAgent.Probe by probe {
            var calls = 0
            override fun notDown(): String? = if (calls++ == 0) null else "screen on"
        }
        val (line, _) = LabAgent.turn(api, woke, 19, "test", { ms -> probe.now += ms })
        assertTrue(line, line.contains("aborted: user: screen on before the start"))
        assertEquals(0L, probe.now)
    }

    @Test
    fun heatStopsAJob() {
        val api = FakeApi("""{"id":"j3","kind":"noop","params":{"seconds":60}}""")
        val probe = FakeProbe()
        probe.onTick = { t -> if (t >= 5_000L) probe.temp = 42.0 }
        val (line, _) = run(api, probe)
        assertTrue(line, line.startsWith("job j3 (noop) aborted: hot"))
    }

    @Test
    fun refusedJobIsFailedNotRun() {
        val api = FakeApi("""{"id":"j4","kind":"gpu-bench"}""")
        val (line, handled) = run(api, FakeProbe())
        assertTrue(handled)
        assertTrue(line, line.contains("failed"))
        assertEquals("failed", api.done["j4"]!!.getString("status"))
    }

    @Test
    fun cpuJobUploadsItsNumbers() {
        val api = FakeApi("""{"id":"j5","kind":"cpu","params":{"seconds":1}}""")
        val (line, _) = run(api, FakeProbe())
        assertEquals("job j5 (cpu) ok", line)
        val summary = api.done["j5"]!!.getJSONObject("summary")
        assertTrue(summary.getInt("blocks") > 0)
        assertNotNull(api.artifacts["j5/cpu.json"])
    }
}
