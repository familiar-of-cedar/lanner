package com.droiddeck.launcher.direct

import android.util.Log

/**
 * The host's handle on the engine's frame pacing. The two functions are implemented in `libgodot_android.so`
 * (tools/direct/engine/pacing/direct_pacing.cpp, exported as `Java_com_droiddeck_launcher_direct_DirectPacingNative_*`); an
 * engine built without the pacing patch has neither, which [call] turns into a logged no-op instead of a crash.
 */
object DirectPacingNative {
    private const val TAG = "DirectPacing"

    /** The frame target in frames per second; the main loop applies it at its next frame. 0 = no target. */
    @JvmStatic external fun nativeSetTarget(fps: Int)

    /** Appends the frame log's new rows to its files (DROIDDECK_DIRECT_FRAMELOG); a no-op when the log is off. */
    @JvmStatic external fun nativeFlushFrameLog()

    fun setTarget(fps: Int): Boolean = call("nativeSetTarget($fps)") { nativeSetTarget(fps) }

    fun flushFrameLog(): Boolean = call("nativeFlushFrameLog") { nativeFlushFrameLog() }

    private fun call(what: String, body: () -> Unit): Boolean = try {
        body(); true
    } catch (e: UnsatisfiedLinkError) {
        Log.w(TAG, "$what: this engine library has no pacing entry point (${e.message})")
        false
    }
}
