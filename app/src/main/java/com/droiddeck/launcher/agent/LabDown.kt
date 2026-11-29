package com.droiddeck.launcher.agent

/**
 * When the lab agent may use the phone (Cedar's rule, 2026-11-28): only when it is "down". That means ALL of
 * screen off, charging, still (no accelerometer motion for [STILL_MS]) and no use for [IDLE_MS] (the screen has
 * been off that long, so nobody has touched it). Anything else is "in use", and a running job stops at once.
 *
 * Pure: the service feeds it [Signals]; tests feed it numbers.
 */
object LabDown {
    const val STILL_MS = 2 * 60_000L
    const val IDLE_MS = 5 * 60_000L

    /** [screenOffSinceMs] and [lastMotionMs] are elapsed-realtime ms; [screenOffSinceMs] is null while the screen is on. */
    data class Signals(
        val nowMs: Long,
        val screenOn: Boolean,
        val locked: Boolean,
        val charging: Boolean,
        val screenOffSinceMs: Long?,
        val lastMotionMs: Long,
    )

    /** null when down, else the first reason it isn't. */
    fun notDownReason(s: Signals): String? = when {
        s.screenOn -> "screen on"
        !s.locked -> "unlocked"
        !s.charging -> "not charging"
        s.screenOffSinceMs == null || s.nowMs - s.screenOffSinceMs < IDLE_MS -> "used in the last 5 min"
        s.nowMs - s.lastMotionMs < STILL_MS -> "moved in the last 2 min"
        else -> null
    }

    fun isDown(s: Signals) = notDownReason(s) == null

    /**
     * Motion from two accelerometer samples (m/s²): any axis changing by more than [threshold] counts, so a pick-up
     * or a tilt shows even though gravity dominates the magnitude.
     */
    fun moved(prev: FloatArray?, cur: FloatArray, threshold: Float = 0.6f): Boolean {
        if (prev == null || prev.size < 3 || cur.size < 3) return false
        return (0 until 3).any { kotlin.math.abs(cur[it] - prev[it]) > threshold }
    }
}

/** Battery and heat (BRIEF-7 §4): skip a job when low or warm, stop one that heats up. */
object LabGuard {
    const val MIN_BATTERY = 50
    const val START_MAX_C = 38.0
    const val STOP_C = 41.0
    /** PowerManager.THERMAL_STATUS_MODERATE / SEVERE. */
    const val START_MAX_STATUS = 1
    const val STOP_STATUS = 3

    /** [thermalStatus] is -1 when unknown. */
    fun skipReason(battery: Int, tempC: Double, thermalStatus: Int): String? = when {
        battery in 0 until MIN_BATTERY -> "battery $battery% < $MIN_BATTERY%"
        tempC >= START_MAX_C -> "warm (${"%.1f".format(tempC)} °C)"
        thermalStatus > START_MAX_STATUS -> "warm (thermal status $thermalStatus)"
        else -> null
    }

    fun stopReason(tempC: Double, thermalStatus: Int): String? = when {
        tempC >= STOP_C -> "hot (${"%.1f".format(tempC)} °C)"
        thermalStatus >= STOP_STATUS -> "hot (thermal status $thermalStatus)"
        else -> null
    }
}
