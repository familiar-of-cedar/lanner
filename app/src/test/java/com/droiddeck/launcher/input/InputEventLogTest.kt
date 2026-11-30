package com.droiddeck.launcher.input

import android.view.KeyEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class InputEventLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun stop() = InputEventLog.stop()

    private fun recorder(max: Long = 1 shl 20, lines: MutableList<String>) = InputEventLog.Recorder(max) { lines += it.trimEnd('\n') }

    @Test fun aPadStateChangeIsOneRowPerEdgeAndNothingWhenUnchanged() {
        val lines = ArrayList<String>()
        val log = recorder(lines = lines)
        val pad = PadState()
        pad.press(PadState.A, true)
        log.pad(pad, 1_000)
        log.pad(pad, 2_000)
        pad.press(PadState.A, false); pad.right = true; pad.press(PadState.Y, true)
        log.pad(pad, 3_000)
        pad.right = false; pad.press(PadState.Y, false); pad.leftTrigger = 0.9f; pad.leftX = -0.8f
        log.pad(pad, 4_000)
        pad.leftTrigger = 0.2f; pad.leftX = 0.1f
        log.pad(pad, 5_000)
        assertEquals(listOf(
            "t_mono_ns,source,code,edge",
            "1000,pad,a,down",
            "3000,pad,a,up", "3000,pad,y,down", "3000,pad,dpad_right,down",
            "4000,pad,y,up", "4000,pad,dpad_right,up", "4000,pad,lt,down", "4000,pad,ls,down",
            "5000,pad,lt,up", "5000,pad,ls,up",
        ), lines)
    }

    @Test fun rowsHoldATimeASourceANameAndAnEdgeAndNothingElse() {
        val lines = ArrayList<String>()
        val log = recorder(lines = lines)
        log.row(12, "touch", InputEventLog.cell(540f, 2399f, 1080, 2400), true)
        log.row(13, "flick", "right", true)
        log.row(14, "key", InputEventLog.keyClass(KeyEvent.KEYCODE_Q), false)
        val row = Regex("""\d+,(pad|touch|flick|key),[a-z0-9_]+,(down|up)""")
        assertEquals(listOf("12,touch,c47,down", "13,flick,right,down", "14,key,letter,up"), lines.drop(1))
        assertTrue(lines.drop(1).all(row::matches))
    }

    @Test fun aTouchIsOnlyACoarseCell() {
        assertEquals("c00", InputEventLog.cell(0f, 0f, 1080, 2400))
        assertEquals("c77", InputEventLog.cell(1079f, 2399f, 1080, 2400))
        assertEquals("c77", InputEventLog.cell(5000f, 5000f, 1080, 2400))
        assertEquals("c00", InputEventLog.cell(-3f, -3f, 1080, 2400))
        assertEquals("c31", InputEventLog.cell(500f, 400f, 1080, 2400))
        assertEquals("touch", InputEventLog.cell(10f, 10f, 0, 0))
    }

    @Test fun aKeyIsLoggedAsItsClassNeverAsTheCharacter() {
        for (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) assertEquals("letter", InputEventLog.keyClass(code))
        for (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) assertEquals("digit", InputEventLog.keyClass(code))
        assertEquals("enter", InputEventLog.keyClass(KeyEvent.KEYCODE_ENTER))
        assertEquals("space", InputEventLog.keyClass(KeyEvent.KEYCODE_SPACE))
        assertEquals("escape", InputEventLog.keyClass(KeyEvent.KEYCODE_ESCAPE))
        assertEquals("right", InputEventLog.keyClass(KeyEvent.KEYCODE_DPAD_RIGHT))
        for (code in listOf(KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_AT, KeyEvent.KEYCODE_SLASH, KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_STAR))
            assertEquals("other", InputEventLog.keyClass(code))
        val names = (0..KeyEvent.getMaxKeyCode()).map(InputEventLog::keyClass).toSet()
        assertEquals(setOf("letter", "digit", "enter", "space", "escape", "tab", "delete", "up", "down", "left", "right",
            "modifier", "function", "back", "other"), names)
    }

    @Test fun theFileStopsAtItsCapAndCountsWhatItDropped() {
        val lines = ArrayList<String>()
        val log = recorder(max = 100, lines = lines)
        repeat(20) { log.row(it.toLong(), "pad", "a", it % 2 == 0) }
        assertTrue(lines.sumOf { it.length + 1 } <= 100)
        assertEquals(20 - (lines.size - 1), log.dropped)
        assertTrue(log.dropped > 0)
    }

    @Test fun offCreatesNoFileAndOnWritesTheSessionsOwnFile() {
        val off = tmp.newFolder("off")
        InputEventLog.start(off, on = false)
        assertFalse(InputEventLog.active)
        InputEventLog.pad(PadState().apply { press(PadState.A, true) })
        InputEventLog.flick("left", true)
        assertEquals(emptyList<String>(), off.list().orEmpty().toList())

        val on = tmp.newFolder("on")
        InputEventLog.start(on, on = true)
        assertTrue(InputEventLog.active)
        InputEventLog.pad(PadState().apply { press(PadState.B, true) })
        InputEventLog.flick("left", true)
        InputEventLog.key(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_7))
        InputEventLog.key(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_7, 3))
        InputEventLog.key(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A))
        InputEventLog.stop()
        assertFalse(InputEventLog.active)
        val rows = File(on, InputEventLog.FILE).readLines()
        assertEquals(InputEventLog.HEADER, rows[0])
        assertEquals(listOf("pad,b,down", "flick,left,down", "key,digit,down"), rows.drop(1).map { it.substringAfter(',') })
        assertEquals(listOf(InputEventLog.FILE), on.list().orEmpty().toList())
    }
}
