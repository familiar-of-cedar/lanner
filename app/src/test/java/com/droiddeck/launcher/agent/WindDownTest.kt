package com.droiddeck.launcher.agent

import com.droiddeck.launcher.agent.WindDown.Action
import com.droiddeck.launcher.agent.WindDown.Inputs
import com.droiddeck.launcher.agent.WindDown.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The wind-down state machine (Cedar 2026-11-29: "no need to immediately stop. Just wind down slowly"). */
class WindDownTest {
    private fun inp(now: Long, busy: Boolean = false, battery: Int = 80, session: Boolean = true, game: Boolean = true,
                    stop: Boolean = false) = Inputs(now, busy, battery, session, game, stop)

    @Test fun idleMachineDoesNothingAndAllowsAll() {
        val m = WindDown.Machine()
        assertEquals(Action.NONE, m.tick(inp(0, battery = 3, stop = true)))
        for (x in listOf("start", "input", "wake", "lab", "ping")) assertTrue(m.allows(x))
    }

    @Test fun onlyStateScreenshotAndStopWhileWinding() {
        val m = WindDown.Machine()
        assertTrue(m.begin(0, "unlock"))
        assertFalse(m.begin(5, "touch")) // already winding: no restart
        for (x in listOf("ping", "state", "screenshot", "stop")) assertTrue(x, m.allows(x))
        for (x in listOf("start", "input", "wake", "launch", "hide", "autotest", "ui", "layout", "guest", "lab")) assertFalse(x, m.allows(x))
    }

    @Test fun fullPathStepBackgroundQuitStopReport() {
        val m = WindDown.Machine()
        m.begin(1_000, "touch")
        assertEquals(Action.NONE, m.tick(inp(2_000, busy = true)))   // the step still runs
        assertEquals(Phase.FINISHING, m.phase)
        assertEquals(Action.BACKGROUND, m.tick(inp(31_000)))          // step done after 30 s
        assertEquals(Action.QUIT_GAME, m.tick(inp(31_500)))
        assertEquals(Action.NONE, m.tick(inp(40_000)))                // the game saves and quits by itself
        assertEquals(Action.STOP_SESSION, m.tick(inp(51_000, game = false)))
        assertEquals(Action.NONE, m.tick(inp(52_000, game = false)))
        assertEquals(Action.REPORT, m.tick(inp(61_000, session = false, game = false)))
        assertEquals(Phase.DONE, m.phase)
        val t = m.timings()
        assertEquals(30.0, t["step_done_s"]); assertEquals(30.5, t["quit_asked_s"]); assertEquals(50.0, t["game_quit_s"])
        assertEquals(50.0, t["stop_asked_s"]); assertEquals(60.0, t["done_s"])
        assertEquals(false, t["step_cut"]); assertEquals(false, t["quit_timed_out"]); assertNull(t["hard_stop"])
        assertTrue(m.line(), m.line().startsWith("wound down after touch: step 30 s, game quit 50 s, done 60 s"))
        m.reset()
        assertEquals(Phase.IDLE, m.phase)
        assertTrue(m.allows("start"))
    }

    @Test fun stepIsCutAtThreeMinutes() {
        val m = WindDown.Machine()
        m.begin(0, "unlock")
        assertEquals(Action.NONE, m.tick(inp(WindDown.STEP_CAP_MS - 1, busy = true)))
        assertEquals(Action.BACKGROUND, m.tick(inp(WindDown.STEP_CAP_MS, busy = true)))
        assertEquals(true, m.timings()["step_cut"])
    }

    @Test fun gameThatDoesNotQuitGetsTheCleanStopAfterTheCap() {
        val m = WindDown.Machine()
        m.begin(0, "touch")
        assertEquals(Action.BACKGROUND, m.tick(inp(0)))
        assertEquals(Action.QUIT_GAME, m.tick(inp(500)))
        assertEquals(Action.NONE, m.tick(inp(500 + WindDown.QUIT_CAP_MS - 1)))
        assertEquals(Action.STOP_SESSION, m.tick(inp(500 + WindDown.QUIT_CAP_MS)))
        assertEquals(true, m.timings()["quit_timed_out"])
        // the session never ends: report anyway after the stop cap, so the machine is free again
        assertEquals(Action.REPORT, m.tick(inp(500 + WindDown.QUIT_CAP_MS + WindDown.STOP_CAP_MS)))
    }

    @Test fun noGameSkipsTheQuitAndNoSessionSkipsTheStop() {
        val a = WindDown.Machine().apply { begin(0, "key") }
        assertEquals(Action.BACKGROUND, a.tick(inp(0, game = false)))
        assertEquals(Action.STOP_SESSION, a.tick(inp(500, game = false)))
        val b = WindDown.Machine().apply { begin(0, "key") } // a lab bench: no session at all
        assertEquals(Action.BACKGROUND, b.tick(inp(10, session = false, game = false)))
        assertEquals(Action.REPORT, b.tick(inp(20, session = false, game = false)))
        // the game exits between the step and the quit: no Alt+F4 to whatever is left
        val c = WindDown.Machine().apply { begin(0, "key") }
        assertEquals(Action.BACKGROUND, c.tick(inp(0)))
        assertEquals(Action.STOP_SESSION, c.tick(inp(500, game = false)))
        assertEquals(-1.0, c.timings()["quit_asked_s"])
    }

    @Test fun hardStopOnlyForLowBatteryOrNotificationStop() {
        for (phaseTicks in 0..3) {
            val m = WindDown.Machine().apply { begin(0, "touch") }
            repeat(phaseTicks) { m.tick(inp(1_000L * (it + 1))) }
            assertEquals(Action.HARD_STOP, m.tick(inp(10_000, battery = 14)))
            assertTrue(m.line(), m.line().startsWith("hard stop (battery 14 %"))
        }
        val m = WindDown.Machine().apply { begin(0, "touch") }
        assertEquals(Action.NONE, m.tick(inp(1, busy = true, battery = 15)))  // 15 % is not below 15 %
        assertEquals(Action.NONE, m.tick(inp(2, busy = true, battery = -1)))  // unknown is not low
        assertEquals(Action.HARD_STOP, m.tick(inp(3, busy = true, stop = true)))
        assertEquals("Stop on the notification", m.hard)
        assertFalse(m.active)
    }
}
