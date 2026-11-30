package com.droiddeck.launcher.input

import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.File
import java.io.FileOutputStream

/**
 * The opt-in input-timing log (experiment input-log, off by default; docs/direct/input-3.md): one row per input edge in
 * input.csv of the session's log folder (Lanner Direct: files/direct/logs), so tools/bench/input_bursts.py can read the
 * player's real cadence. A row is a CLOCK_MONOTONIC time, where the input came from, a name for it and down or up, and
 * nothing else: no typed character (a keyboard key is logged as its class: letter, digit, or a non-text key's name), no
 * touch position beyond an 8 x 8 cell, no screen content. The file stays on the phone: the telemetry upload takes only
 * named files and this is not one of them, and the log sharing and agent bundles leave it out
 * ([com.droiddeck.launcher.session.EnhancedSessionLogShare]).
 */
object InputEventLog {
    const val FILE = "input.csv"
    const val HEADER = "t_mono_ns,source,code,edge"
    /** About 150 000 rows: hours of play. Rows after the cap are dropped and counted in the last line. */
    const val MAX_BYTES = 4L shl 20
    const val CELLS = 8
    private const val TAG = "InputEventLog"
    private const val FLUSH_ROWS = 64
    private const val FLUSH_MS = 1_000L

    /** The rows themselves; [write] gets whole lines and may be called on any thread that logs an input. */
    class Recorder(private val maxBytes: Long, private val write: (String) -> Unit) {
        private val last = PadState()
        private var lt = false
        private var rt = false
        private var ls = false
        private var rs = false
        private var bytes = 0L
        var dropped = 0
            private set

        init { emit(HEADER) }

        private fun emit(line: String) {
            val size = line.length + 1L
            if (bytes + size > maxBytes) { dropped++; return }
            bytes += size
            write(line + "\n")
        }

        @Synchronized
        fun row(timeNs: Long, source: String, code: String, down: Boolean) = emit("$timeNs,$source,$code,${if (down) "down" else "up"}")

        /** One row per button, d-pad direction, trigger or stick that crossed its threshold since the last state. */
        @Synchronized
        fun pad(state: PadState, timeNs: Long) {
            for ((button, name) in BUTTONS) {
                val now = state.isDown(button)
                if (now != last.isDown(button)) row(timeNs, "pad", name, now)
            }
            if (state.up != last.up) row(timeNs, "pad", "dpad_up", state.up)
            if (state.right != last.right) row(timeNs, "pad", "dpad_right", state.right)
            if (state.down != last.down) row(timeNs, "pad", "dpad_down", state.down)
            if (state.left != last.left) row(timeNs, "pad", "dpad_left", state.left)
            val nowLt = state.leftTrigger > 0.5f
            val nowRt = state.rightTrigger > 0.5f
            val nowLs = maxOf(kotlin.math.abs(state.leftX), kotlin.math.abs(state.leftY)) > 0.5f
            val nowRs = maxOf(kotlin.math.abs(state.rightX), kotlin.math.abs(state.rightY)) > 0.5f
            if (nowLt != lt) { lt = nowLt; row(timeNs, "pad", "lt", nowLt) }
            if (nowRt != rt) { rt = nowRt; row(timeNs, "pad", "rt", nowRt) }
            if (nowLs != ls) { ls = nowLs; row(timeNs, "pad", "ls", nowLs) }
            if (nowRs != rs) { rs = nowRs; row(timeNs, "pad", "rs", nowRs) }
            last.copyFrom(state)
        }
    }

    private val BUTTONS = listOf(
        PadState.A to "a", PadState.B to "b", PadState.X to "x", PadState.Y to "y", PadState.LB to "lb", PadState.RB to "rb",
        PadState.SELECT to "back", PadState.START to "start", PadState.L3 to "l3", PadState.R3 to "r3",
        PadState.GUIDE to "guide", PadState.QAM to "qam",
    )

    /** "c<column><row>" of an 8 x 8 grid over the view, or "touch" when the size is unknown. */
    fun cell(x: Float, y: Float, width: Int, height: Int): String {
        if (width <= 0 || height <= 0) return "touch"
        val column = (x * CELLS / width).toInt().coerceIn(0, CELLS - 1)
        val row = (y * CELLS / height).toInt().coerceIn(0, CELLS - 1)
        return "c$column$row"
    }

    /** What a key is, never which character: text keys collapse to their class. */
    fun keyClass(keyCode: Int): String = when (keyCode) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> "letter"
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9, in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> "digit"
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "enter"
        KeyEvent.KEYCODE_SPACE -> "space"
        KeyEvent.KEYCODE_ESCAPE -> "escape"
        KeyEvent.KEYCODE_TAB -> "tab"
        KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> "delete"
        KeyEvent.KEYCODE_DPAD_UP -> "up"
        KeyEvent.KEYCODE_DPAD_DOWN -> "down"
        KeyEvent.KEYCODE_DPAD_LEFT -> "left"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT, KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT,
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT, KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> "modifier"
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> "function"
        KeyEvent.KEYCODE_BACK -> "back"
        else -> "other"
    }

    @Volatile private var recorder: Recorder? = null
    private val lock = Any()
    private var out: FileOutputStream? = null
    private val pending = StringBuilder()
    private var rows = 0
    private var lastFlush = 0L

    val active: Boolean get() = recorder != null

    /** Starts a fresh input.csv in [dir] when [on]; with the switch off nothing is created and every hook returns at once. */
    fun start(dir: File?, on: Boolean) {
        stop()
        if (!on || dir == null) return
        synchronized(lock) {
            out = runCatching { dir.mkdirs(); FileOutputStream(File(dir, FILE), false) }
                .onFailure { Log.w(TAG, "input timing log not started", it) }.getOrNull() ?: return
            pending.setLength(0); rows = 0; lastFlush = System.nanoTime()
            recorder = Recorder(MAX_BYTES, ::append)
        }
        Log.i(TAG, "input timing log on: ${File(dir, FILE)} (times and input names only; stays on this device)")
    }

    fun stop() {
        val ended = recorder ?: return
        recorder = null
        synchronized(lock) {
            if (ended.dropped > 0) pending.append("# ${ended.dropped} rows dropped at the $MAX_BYTES byte cap\n")
            flushLocked()
            runCatching { out?.close() }
            out = null
        }
    }

    private fun append(line: String) = synchronized(lock) {
        pending.append(line)
        val now = System.nanoTime()
        if (++rows % FLUSH_ROWS == 0 || now - lastFlush > FLUSH_MS * 1_000_000) { lastFlush = now; flushLocked() }
    }

    private fun flushLocked() {
        if (pending.isEmpty()) return
        runCatching { out?.write(pending.toString().toByteArray(Charsets.US_ASCII)) }
        pending.setLength(0)
    }

    @JvmStatic
    fun pad(state: PadState) { recorder?.pad(state, System.nanoTime()) }

    fun flick(direction: String, down: Boolean) { recorder?.row(System.nanoTime(), "flick", direction, down) }

    /** Event times are uptimeMillis, the same clock as System.nanoTime() on Android. */
    fun touch(event: MotionEvent, width: Int, height: Int) {
        val log = recorder ?: return
        val down = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> false
            else -> return
        }
        val index = event.actionIndex
        log.row(event.eventTime * 1_000_000L, "touch", cell(event.getX(index), event.getY(index), width, height), down)
    }

    fun key(event: KeyEvent) {
        val log = recorder ?: return
        if (event.repeatCount > 0 || KeyEvent.isGamepadButton(event.keyCode) || PadBridge.isControllerKeyEvent(event)) return
        val down = when (event.action) { KeyEvent.ACTION_DOWN -> true; KeyEvent.ACTION_UP -> false; else -> return }
        log.row(event.eventTime * 1_000_000L, "key", keyClass(event.keyCode), down)
    }
}
