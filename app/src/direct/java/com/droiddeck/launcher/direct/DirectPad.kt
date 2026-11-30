package com.droiddeck.launcher.direct

import android.util.Log
import com.droiddeck.launcher.input.PadBridge
import com.droiddeck.launcher.input.PadState
import org.godotengine.godot.GodotLib

/**
 * Lanner's on-screen pad as a Godot joypad: each change of the merged [PadState] becomes joypad calls straight into the
 * engine's input queue (no evdev, no fake-input ring, no Steam Input). The raw numbers are the ones Godot's own Android
 * input handler sends, so the engine's "Default Android Gamepad" mapping turns them into A/B/X/Y, shoulders, sticks,
 * triggers and the d-pad.
 *
 * Calls are made on the thread the touch arrived on. Input::joy_button and joy_axis lock and queue, and the engine flushes
 * the queue at the start of its next frame, so going through the render thread's runnable queue would only add a hop.
 *
 * [onEvent] is the input-timing hook: it gets System.nanoTime() (CLOCK_MONOTONIC on Android, the clock of the engine's
 * log times and frame times) just before the event is handed to the engine.
 */
class DirectPad(private val device: Int = DEVICE) : PadBridge.PadSink {
    private val last = PadState()
    private var connected = false
    @Volatile var onEvent: ((kind: String, index: Int, value: Float, monotonicNs: Long) -> Unit)? = null

    /** After the engine's main loop has started; before that there is no Input singleton to tell. */
    @Synchronized
    fun connect() {
        if (connected) return
        GodotLib.joyconnectionchanged(device, true, NAME)
        connected = true
        Log.i(TAG, "on-screen pad connected as joypad $device")
    }

    @Synchronized
    fun disconnect() {
        if (!connected) return
        connected = false
        runCatching { GodotLib.joyconnectionchanged(device, false, NAME) }
    }

    @Synchronized
    override fun onPad(state: PadState) {
        if (!connected) return
        for ((pad, raw) in BUTTONS) {
            val down = state.isDown(pad)
            if (down != last.isDown(pad)) {
                onEvent?.invoke("button", raw, if (down) 1f else 0f, System.nanoTime())
                GodotLib.joybutton(device, raw, down)
            }
        }
        if (state.hatX() != last.hatX() || state.hatY() != last.hatY()) {
            onEvent?.invoke("hat", state.hatX(), state.hatY().toFloat(), System.nanoTime())
            GodotLib.joyhat(device, state.hatX(), state.hatY())
        }
        axis(0, state.leftX, last.leftX); axis(1, state.leftY, last.leftY)
        axis(2, state.rightX, last.rightX); axis(3, state.rightY, last.rightY)
        axis(4, state.leftTrigger, last.leftTrigger); axis(5, state.rightTrigger, last.rightTrigger)
        last.copyFrom(state)
    }

    /**
     * The latency probe's entry (DirectPadProbe): one edge of one input, through the same timing hook and the same engine
     * calls as a change of the on-screen pad. [eventNs] is the System.nanoTime() the probe took for this edge. False when
     * the pad is not connected to the engine yet.
     */
    @Synchronized
    fun probe(input: DirectPadProbe.PadInput, down: Boolean, eventNs: Long): Boolean {
        if (!connected) return false
        val button = input.button
        if (button != null) {
            onEvent?.invoke("button", button, if (down) 1f else 0f, eventNs)
            GodotLib.joybutton(device, button, down)
        } else {
            val x = if (down) input.hatX else last.hatX()
            val y = if (down) input.hatY else last.hatY()
            onEvent?.invoke("hat", x, y.toFloat(), eventNs)
            GodotLib.joyhat(device, x, y)
        }
        return true
    }

    private fun axis(index: Int, now: Float, before: Float) {
        if (now == before) return
        onEvent?.invoke("axis", index, now, System.nanoTime())
        GodotLib.joyaxis(device, index, now)
    }

    companion object {
        private const val TAG = "DirectPad"
        /** Godot's own handler numbers real controllers from 0; this stays clear of them (the engine allows 16). */
        const val DEVICE = 15
        /** The game picks button glyphs from the joypad name (Xbox, XInput, PS4, PS5, DualSense, Switch); the on-screen
         *  pad has Xbox letters, so the name says so (docs/direct/interfaces.md, I3). */
        const val NAME = "Lanner on-screen pad (Xbox 360 layout)"
        /** PadState button to the raw button of Godot's default Android mapping (a:b0 b:b1 x:b2 y:b3 back:b4 start:b6 ...). */
        private val BUTTONS = listOf(
            PadState.A to 0, PadState.B to 1, PadState.X to 2, PadState.Y to 3, PadState.SELECT to 4, PadState.START to 6,
            PadState.L3 to 7, PadState.R3 to 8, PadState.LB to 9, PadState.RB to 10,
        )
    }
}
