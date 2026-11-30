package com.droiddeck.launcher.direct

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The pad with Steam present and the Direct press-to-screen probe (docs/direct/input-2.md): the host parts that need no engine. */
class DirectPadProbeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val id = "0f8fad5b-d9cb-469f-a165-70867728950e"
    private val region = intArrayOf(2500, 2500, 5000, 5000)

    @Test fun padInputsUseDirectPadsRawNumbers() {
        // DirectPad.BUTTONS: a:0 b:1 x:2 y:3 select:4 start:6 l3:7 r3:8 lb:9 rb:10; the d-pad is the hat
        assertEquals(DirectPadProbe.PadInput("pad:a", 0), DirectPadProbe.input("pad:a"))
        assertEquals(DirectPadProbe.PadInput("pad:start", 6), DirectPadProbe.input("PAD:Start"))
        assertEquals(DirectPadProbe.PadInput("pad:rb", 10), DirectPadProbe.input("rb"))
        assertEquals(DirectPadProbe.PadInput("pad:down", null, 0, 1), DirectPadProbe.input("pad:down"))
        assertEquals(DirectPadProbe.PadInput("pad:up", null, 0, -1), DirectPadProbe.input("pad:up"))
        assertEquals(DirectPadProbe.PadInput("pad:left", null, -1, 0), DirectPadProbe.input("pad:left"))
        assertEquals(DirectPadProbe.PadInput("pad:right", null, 1, 0), DirectPadProbe.input("pad:right"))
        for (bad in listOf("key:enter", "tap:0.5,0.5", "pad:", "pad:guide")) {
            try { DirectPadProbe.input(bad); fail("$bad was accepted") } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("not a pad input")) }
        }
    }

    @Test fun requestIsValidatedAndClamped() {
        val r = DirectPadProbe.request(id, arrayOf("pad:down", "pad:up"), 500, 5, 5_000, 99_999, region, -3)
        assertEquals(listOf("pad:down", "pad:up"), r.inputs.map { it.name })
        assertEquals(DirectPadProbe.MAX_COUNT, r.count); assertEquals(100, r.gapMs); assertEquals(1_000, r.holdMs); assertEquals(3_000, r.watchMs); assertEquals(0, r.first)
        fun refused(inputs: Array<String>?, region: IntArray?, id: String = this.id): String =
            try { DirectPadProbe.request(id, inputs, 10, 400, 60, 1_600, region, 0); "accepted" } catch (e: IllegalArgumentException) { e.message!! }
        assertTrue(refused(null, region).startsWith("inputs is required"))
        assertTrue(refused(arrayOf(), region).startsWith("inputs is required"))
        assertTrue(refused(arrayOf("pad:down"), null).startsWith("region is required"))
        assertTrue(refused(arrayOf("pad:down"), intArrayOf(9000, 0, 2000, 100)).startsWith("region is required"))
        assertTrue(refused(arrayOf("pad:down"), intArrayOf(0, 0, 0, 100)).startsWith("region is required"))
        assertTrue(refused(arrayOf("pad:down"), region, "../../etc/passwd").contains("not a UUID"))
        assertTrue(refused(arrayOf("key:x"), region).contains("not a pad input"))
    }

    @Test fun regionAndSampleSizeStayInsideTheSurface() {
        assertArrayEquals(intArrayOf(568, 254, 1704, 762), DirectPadProbe.regionRect(region, 2272, 1017))
        assertArrayEquals(intArrayOf(0, 0, 2272, 1017), DirectPadProbe.regionRect(intArrayOf(0, 0, 10_000, 10_000), 2272, 1017))
        // a sliver at the edge is still one pixel, inside
        assertArrayEquals(intArrayOf(2271, 1016, 2272, 1017), DirectPadProbe.regionRect(intArrayOf(9999, 9999, 1, 1), 2272, 1017))
        assertEquals(64 to 28, DirectPadProbe.sampleSize(1136, 508))
        assertEquals(40 to 30, DirectPadProbe.sampleSize(40, 30))
        assertEquals(1 to 64, DirectPadProbe.sampleSize(3, 900))
    }

    private fun picture(value: Int, size: Int = 64 * 28) = IntArray(size) { (0xff shl 24) or (value shl 16) or (value shl 8) or value }

    @Test fun differenceIsMeanBrightnessInSixteenths() {
        assertEquals(0, DirectPadProbe.difference(picture(100), picture(100)))
        assertEquals(16, DirectPadProbe.difference(picture(100), picture(101)))
        val half = picture(100).also { for (i in 0 until it.size / 2) it[i] = picture(140, 1)[0] }
        assertEquals(40 * 16 / 2, DirectPadProbe.difference(picture(100), half))
    }

    @Test fun detectorIgnoresTheNoiseItSawAndSeesAFocusMove() {
        val d = DirectPadProbe.Detector(calibration = 4, floor = 24)
        // an animated background: the still picture wobbles by one brightness step
        d.calibrate(picture(100)); assertFalse(d.ready)
        d.calibrate(picture(101)); d.calibrate(picture(100)); d.calibrate(picture(101))
        assertTrue(d.ready)
        assertEquals(16, d.noise); assertEquals(48, d.threshold)
        assertFalse("the wobble itself", d.changed(picture(101)))
        assertFalse("twice the wobble is still under three times the noise", d.changed(picture(102)))
        // a focus highlight: a tenth of the region gets 60 steps brighter
        val moved = picture(100).also { for (i in 0 until it.size / 10) it[i] = picture(160, 1)[0] }
        assertTrue(d.changed(moved)); assertTrue(d.delta > d.threshold)
        // a perfectly still picture has a floor, so one flipped pixel is not a change
        val still = DirectPadProbe.Detector().also { det -> repeat(4) { det.calibrate(picture(100)) } }
        assertEquals(0, still.noise); assertEquals(24, still.threshold)
        assertFalse(still.changed(picture(100).also { it[0] = picture(255, 1)[0] }))
    }

    @Test fun rowsCarryMicrosecondsAfterThePressOnTheMonotonicClock() {
        val ok = DirectPadProbe.Row("pad:down", DirectPadProbe.STATUS_OK, 5_000_000_000, 5_000_250_000, 5_016_000_000, 5_024_500_000, 6, 16, 300)
        assertEquals("{\"input\":\"pad:down\",\"status\":\"ok\",\"eventNs\":5000000000,\"injectUs\":250,\"lastSameUs\":16000,\"changeUs\":24500," +
            "\"samples\":6,\"noise\":16,\"delta\":300}", DirectPadProbe.rowJson(ok))
        val none = DirectPadProbe.Row("pad:up", DirectPadProbe.STATUS_NO_CHANGE, 7_000_000_000, 7_000_100_000, 0, 0, 200, 0, 3)
        assertTrue(DirectPadProbe.rowJson(none).contains("\"lastSameUs\":null,\"changeUs\":null"))
        val all = DirectPadProbe.resultJson(listOf(ok, none), 1, 64, 28)
        assertTrue(all.startsWith("{\"ok\":true,\"command\":\"direct-latency\",\"clock\":\"CLOCK_MONOTONIC\",\"sample\":[64,28],\"next\":1,\"rows\":[{"))
        assertTrue(all.endsWith("}]}"))
        val failed = DirectPadProbe.resultJson(emptyList(), 0, 0, 0, "the game's \"surface\" was not found")
        assertTrue(failed.contains("\"ok\":false") && failed.contains("DIRECT_PROBE_FAILED") && failed.contains("the game's 'surface' was not found"))
    }

    @Test fun answerFilesLiveInTheAppsOwnFolderUnderTheRequestId() {
        val files = tmp.newFolder("files")
        assertEquals(File(files, "direct/probe/$id.json"), DirectPadProbe.resultFile(files, id))
        assertEquals(File(files, "direct/probe/$id.accepted"), DirectPadProbe.acceptedFile(files, id))
        assertTrue(DirectPadProbe.validId(id)); assertFalse(DirectPadProbe.validId("x")); assertFalse(DirectPadProbe.validId(id.uppercase()))
        val r = DirectPadProbe.request(id, arrayOf("pad:down"), 10, 400, 60, 1_600, region, 0)
        assertEquals(3_000 + 10 * (400 + 17 + 400 + 1_600 + 60L), DirectPadProbe.timeoutMs(r))
    }

    // the switches the lab is given (docs/direct/input-2.md)
    @Test fun padDeviceDefaultsToFifteenAndTakesZeroToFifteen() {
        assertEquals(15, DirectEngine.padDevice(null)); assertEquals(15, DirectEngine.padDevice(""))
        assertEquals(0, DirectEngine.padDevice("0")); assertEquals(7, DirectEngine.padDevice(" 7 "))
        assertEquals(15, DirectEngine.padDevice("16")); assertEquals(15, DirectEngine.padDevice("-1")); assertEquals(15, DirectEngine.padDevice("x"))
    }

    @Test fun theShimsPadSwitchesReachTheEngineOnlyThroughDirectEnv() {
        val files = tmp.newFolder("data/user/0/chat.comb.lanner/files")
        val game = DirectEngine.Game("2868840", File(files, "g"), File(files, "g/a.pck"), "sts2", File(files, "g/d"))
        val paths = DirectEngine.Paths(files, "2868840")
        val plan = DirectEngine.Plan.Ready(game, paths, File(paths.guestHome, ".local/share/SlayTheSpire2"), File(paths.native, "libsteam_api.so"))
        val plain = DirectEngine.environment(plan)
        assertNull("the shim's own default (drop) applies", plain[DirectEngine.ENV_STEAM_OVERLAY_NOTICES])
        assertNull("the shim's own default (steam) applies", plain[DirectEngine.ENV_STEAM_INPUT])
        assertNull(plain[DirectEngine.ENV_PAD_DEVICE])
        val ab = DirectEngine.environment(plan, DirectEngine.parseEnv("LANNER_STEAM_OVERLAY_NOTICES=pass;LANNER_STEAM_INPUT=none;DROIDDECK_DIRECT_PAD_DEVICE=0"))
        assertEquals("pass", ab["LANNER_STEAM_OVERLAY_NOTICES"]); assertEquals("none", ab["LANNER_STEAM_INPUT"]); assertEquals("0", ab["DROIDDECK_DIRECT_PAD_DEVICE"])
    }
}
