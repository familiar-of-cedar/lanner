package com.droiddeck.launcher.direct

import com.droiddeck.launcher.direct.DirectPacing.Profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class DirectPacingTest {
    private val logs = File("/files/direct/logs")

    private fun refuses(block: () -> Unit, needle: String) {
        try { block(); fail("accepted") } catch (e: IllegalArgumentException) { assertTrue(e.message, e.message!!.contains(needle)) }
    }

    @Test fun theTargetSwitchIsParsedAndATypoIsRefused() {
        assertEquals(Profile.AUTO, DirectPacing.setting(null).profile)
        assertEquals(Profile.AUTO, DirectPacing.setting(" Auto ").profile)
        assertEquals(Profile.PERFORMANCE, DirectPacing.setting("performance").profile)
        assertEquals(Profile.BATTERY, DirectPacing.setting("battery").profile)
        assertEquals(Profile.OFF, DirectPacing.setting("off").profile)
        assertEquals(Profile.OFF, DirectPacing.setting("0").profile)
        val fixed = DirectPacing.setting("90")
        assertEquals(Profile.FIXED, fixed.profile); assertEquals(90, fixed.fixed)
        for (bad in listOf("sixty", "9", "241", "-1", "60fps")) refuses({ DirectPacing.setting(bad) }, "DROIDDECK_DIRECT_FPS_TARGET")
    }

    @Test fun autoFollowsThePowerStateAndTheOthersDoNot() {
        val auto = DirectPacing.setting("auto")
        assertEquals(120, DirectPacing.profileTarget(auto, plugged = true))
        assertEquals(60, DirectPacing.profileTarget(auto, plugged = false))
        assertEquals(120, DirectPacing.profileTarget(DirectPacing.setting("performance"), plugged = false))
        assertEquals(60, DirectPacing.profileTarget(DirectPacing.setting("battery"), plugged = true))
        assertEquals(75, DirectPacing.profileTarget(DirectPacing.setting("75"), plugged = true))
        assertNull(DirectPacing.profileTarget(DirectPacing.setting("off"), plugged = true))
        // the two rates are switches too
        assertEquals(90, DirectPacing.profileTarget(auto, plugged = true, performance = 90, battery = 45))
        assertEquals(45, DirectPacing.profileTarget(auto, plugged = false, performance = 90, battery = 45))
        refuses({ DirectPacing.rate("1000", "X", 120) }, "X=1000")
        assertEquals(120, DirectPacing.rate("", "X", 120))
    }

    @Test fun theThermalCapOnlyEverLowersTheTarget() {
        assertEquals(120, DirectPacing.effective(120, null))
        assertEquals(60, DirectPacing.effective(120, 60))
        assertEquals(60, DirectPacing.effective(60, 60))
        assertEquals(60, DirectPacing.effective(60, 120)) // a stale cap above the target changes nothing
        assertNull(DirectPacing.effective(null, 60))
    }

    @Test fun theGovernorStepsOneHundredTwentyDownToSixtyAndBackAndNeverBelowTheBatteryRate() {
        val g = DirectPacing.thermalGovernor(120)
        assertEquals(listOf(120, 60), g.ladder)
        var t = 0L
        // a cool phone: nothing
        for (i in 0 until 30) { assertNull(g.sample(0.4f, 1, t)); t += 5_000 }
        // hot: 0.97 for 10 s steps down once
        var stepped: Int? = null
        for (i in 0 until 4) { stepped = g.sample(0.97f, 2, t) ?: stepped; t += 5_000 }
        assertEquals(60, stepped)
        // still hot: there is nothing below 60
        for (i in 0 until 40) { assertNull(g.sample(0.99f, 3, t)); t += 5_000 }
        // cooled to 0.7 for 30 s: back up
        var up: Int? = null
        for (i in 0 until 9) { up = g.sample(0.7f, 1, t) ?: up; t += 5_000 }
        assertEquals(120, up)
        assertEquals(120, g.cap)
    }

    @Test fun aSevereStatusStepsDownEvenWithNoHeadroomReading() {
        val g = DirectPacing.thermalGovernor(120)
        var t = 0L; var stepped: Int? = null
        for (i in 0 until 4) { stepped = g.sample(Float.NaN, 3, t) ?: stepped; t += 5_000 }
        assertEquals(60, stepped)
    }

    @Test fun aBatteryTargetHasNoLadder() {
        assertEquals(listOf(60), DirectPacing.thermalLadder(60, 60))
        assertEquals(listOf(45), DirectPacing.thermalLadder(45, 60))
        assertEquals(listOf(120, 60), DirectPacing.thermalLadder(120, 60))
        val g = DirectPacing.thermalGovernor(60)
        var t = 0L
        for (i in 0 until 60) { assertNull(g.sample(1.2f, 3, t)); t += 5_000 }
    }

    @Test fun displayRequestsAreSeparableByASwitch() {
        assertEquals("rate,mode,touch,surface", DirectPacing.requests(null).toString())
        assertEquals("rate,mode,touch,surface", DirectPacing.requests("all").toString())
        assertEquals("none", DirectPacing.requests("none").toString())
        assertFalse(DirectPacing.requests("none").any)
        assertEquals("surface", DirectPacing.requests("surface").toString())
        assertEquals("mode,touch", DirectPacing.requests("touch, mode").toString())
        assertEquals("rate", DirectPacing.requests("rate").toString())
        refuses({ DirectPacing.requests("rate,fps") }, "unknown request fps")
        assertEquals(0, DirectPacing.strategy(null)); assertEquals(1, DirectPacing.strategy("always"))
        assertEquals(0, DirectPacing.compat(null)); assertEquals(1, DirectPacing.compat("fixed"))
        refuses({ DirectPacing.strategy("x") }, "seamless or always")
        refuses({ DirectPacing.compat("x") }, "default or fixed")
        assertTrue(DirectPacing.thermalOn(null)); assertFalse(DirectPacing.thermalOn("off"))
    }

    private val m60 = DirectPacing.ModeInfo(1, 2424, 1080, 60f)
    private val m120 = DirectPacing.ModeInfo(2, 2424, 1080, 120f)
    private val other = DirectPacing.ModeInfo(3, 1616, 720, 120f)

    @Test fun theModeIsTheOneAtTheRateAndTheCurrentResolution() {
        val modes = listOf(m60, m120, other)
        assertEquals(1, DirectPacing.pickMode(modes, m120, 60f)!!.id)
        assertEquals(2, DirectPacing.pickMode(modes, m60, 120f)!!.id)
        assertEquals(2, DirectPacing.pickMode(modes, m60, 119.96f)!!.id)
        assertNull("no 90 Hz mode", DirectPacing.pickMode(modes, m60, 90f))
        // a mode of another size is never chosen, even at the right rate
        assertEquals(2, DirectPacing.pickMode(listOf(other, m120), m60, 120f)!!.id)
        assertNull(DirectPacing.pickMode(listOf(other), m60, 120f))
    }

    @Test fun theLauncherResolvesAutoAgainstThePowerStateAndSetsTheEngineDefaults() {
        val plugged = DirectPacing.launch(emptyMap(), plugged = true, logsDir = logs, nowStamp = "T")
        assertEquals(120, plugged.target)
        assertEquals("120", plugged.env[DirectPacing.ENV_TARGET])
        assertEquals("auto", plugged.env[DirectPacing.ENV_PROFILE])
        assertEquals("force", plugged.env[DirectPacing.ENV_CLAMP])
        assertEquals("off", plugged.env[DirectPacing.ENV_SWAPPY])
        assertEquals("auto", plugged.env[DirectPacing.ENV_PACER])
        val battery = DirectPacing.launch(emptyMap(), plugged = false, logsDir = logs, nowStamp = "T")
        assertEquals("60", battery.env[DirectPacing.ENV_TARGET])
        assertEquals("120", battery.env[DirectPacing.ENV_PERFORMANCE]); assertEquals("60", battery.env[DirectPacing.ENV_BATTERY])
    }

    @Test fun offIsStockAndAddsNoDefaults() {
        val off = DirectPacing.launch(mapOf(DirectPacing.ENV_TARGET to "off"), plugged = true, logsDir = logs, nowStamp = "T")
        assertNull(off.target)
        assertEquals("0", off.env[DirectPacing.ENV_TARGET]); assertEquals("off", off.env[DirectPacing.ENV_PROFILE])
        assertFalse(off.env.containsKey(DirectPacing.ENV_CLAMP)); assertFalse(off.env.containsKey(DirectPacing.ENV_SWAPPY))
    }

    @Test fun theUsersOwnSwitchesStayTheirs() {
        val l = DirectPacing.launch(mapOf(DirectPacing.ENV_SWAPPY to "2", DirectPacing.ENV_PACER to "vsync", DirectPacing.ENV_CLAMP to "min"),
            plugged = false, logsDir = logs, nowStamp = "T")
        assertFalse(l.env.containsKey(DirectPacing.ENV_SWAPPY)); assertFalse(l.env.containsKey(DirectPacing.ENV_PACER)); assertFalse(l.env.containsKey(DirectPacing.ENV_CLAMP))
        // merged the way DirectLaunchActivity does it (extra + launch.env): theirs survive, the numeric target replaces "auto"
        val merged = mapOf(DirectPacing.ENV_TARGET to "auto", DirectPacing.ENV_SWAPPY to "2") + l.env
        assertEquals("60", merged[DirectPacing.ENV_TARGET]); assertEquals("2", merged[DirectPacing.ENV_SWAPPY])
    }

    @Test fun theOldRefreshSwitchAloneIsADisplayRequestWithTheGamesLimitLeftAlone() {
        val l = DirectPacing.launch(mapOf(DirectPacing.ENV_REFRESH_HZ to "120"), plugged = false, logsDir = logs, nowStamp = "T")
        assertEquals(120, l.target)
        assertEquals("fixed", l.env[DirectPacing.ENV_PROFILE])
        assertEquals("off", l.env[DirectPacing.ENV_CLAMP])
        // a target given as well wins
        val both = DirectPacing.launch(mapOf(DirectPacing.ENV_REFRESH_HZ to "120", DirectPacing.ENV_TARGET to "battery"), plugged = true, logsDir = logs, nowStamp = "T")
        assertEquals(60, both.target); assertEquals("force", both.env[DirectPacing.ENV_CLAMP])
    }

    @Test fun theFrameLogSwitchBecomesAFolderUnderTheLogs() {
        assertEquals("/files/direct/logs/frames/20261130-101500",
            DirectPacing.launch(mapOf(DirectPacing.ENV_FRAMELOG to "1"), true, logs, "20261130-101500").env[DirectPacing.ENV_FRAMELOG])
        assertEquals("/sdcard/x", DirectPacing.launch(mapOf(DirectPacing.ENV_FRAMELOG to "/sdcard/x"), true, logs, "T").env[DirectPacing.ENV_FRAMELOG])
        assertEquals("", DirectPacing.launch(mapOf(DirectPacing.ENV_FRAMELOG to "off"), true, logs, "T").env[DirectPacing.ENV_FRAMELOG])
        assertNull(DirectPacing.launch(emptyMap(), true, logs, "T").env[DirectPacing.ENV_FRAMELOG])
    }

    @Test fun aBadPacingSwitchRefusesTheLaunchWithTheReason() {
        refuses({ DirectPacing.launch(mapOf(DirectPacing.ENV_TARGET to "fast"), true, logs, "T") }, "DROIDDECK_DIRECT_FPS_TARGET=fast")
        refuses({ DirectPacing.launch(mapOf(DirectPacing.ENV_REQUESTS to "everything"), true, logs, "T") }, "unknown request")
        refuses({ DirectPacing.launch(mapOf(DirectPacing.ENV_THERMAL to "maybe"), true, logs, "T") }, "on or off")
        refuses({ DirectPacing.launch(mapOf(DirectPacing.ENV_BATTERY to "5"), true, logs, "T") }, "DROIDDECK_DIRECT_BATTERY_FPS")
    }

    @Test fun pluggedIsAnyChargerAndTheDecisionLineSaysWhy() {
        assertTrue(DirectPacing.plugged(1)); assertTrue(DirectPacing.plugged(2)); assertFalse(DirectPacing.plugged(0))
        val line = DirectPacing.line("thermal governor, headroom 0.97, status 2", 60, 120, 60, true)
        assertTrue(line, line.startsWith("frame target 60 fps (thermal governor, headroom 0.97, status 2; profile 120, thermal cap 60, power plugged)"))
        assertNotNull(DirectPacing.line("x", null, null, null, null))
    }
}
