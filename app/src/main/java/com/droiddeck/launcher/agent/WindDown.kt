package com.droiddeck.launcher.agent

/**
 * What happens when the person starts using the phone (unlock, touch, another app to the front) while a remote session
 * or a lab job runs. Cedar, 2026-11-29 05:38: "And when I start using the phone no need to immediately stop. Just wind
 * down slowly."
 *
 *  1. [Phase.FINISHING]: no new remote commands or lab jobs except [ALLOWED]; the current step (remote command, bench
 *     arm) may finish, for at most [STEP_CAP_MS].
 *  2. [Action.BACKGROUND]: the session drops to background priority (lowest frame cap, wake locks off, no GPU clock pin,
 *     its screen goes behind whatever the person opened and never comes back on its own).
 *  3. [Phase.QUITTING]: a running game is asked to quit through its own quit path ([Action.QUIT_GAME]); it gets up to
 *     [QUIT_CAP_MS] to save and exit by itself. Nothing kills it meanwhile.
 *  4. [Phase.STOPPING]: the session stops the normal clean way (Steam asked to exit, then teardown).
 *  5. [Phase.DONE]: [Action.REPORT] with [timings].
 *
 * Hard stop at once ([Action.HARD_STOP]) only when the battery drops below [HARD_BATTERY] % or the person taps Stop on
 * the remote-control notification.
 *
 * Pure: the caller feeds [Inputs] and does the actions; tests feed numbers.
 */
object WindDown {
    const val STEP_CAP_MS = 3 * 60_000L
    const val QUIT_CAP_MS = 90_000L
    const val STOP_CAP_MS = 60_000L
    const val HARD_BATTERY = 15

    /** Remote methods still taken while winding down. "ping" is the CLI's state call. */
    val ALLOWED = setOf("ping", "state", "screenshot", "stop")

    enum class Phase { IDLE, FINISHING, QUITTING, STOPPING, DONE }
    enum class Action { NONE, BACKGROUND, QUIT_GAME, STOP_SESSION, HARD_STOP, REPORT }

    data class Inputs(
        val nowMs: Long,
        /** A remote command or bench arm is still running. */
        val stepBusy: Boolean,
        /** 0..100, -1 unknown (never a hard stop). */
        val battery: Int,
        val sessionRunning: Boolean,
        val gameRunning: Boolean,
        /** Stop tapped on the remote-control notification. */
        val stopPressed: Boolean = false,
    )

    fun hardStopReason(battery: Int, stopPressed: Boolean): String? = when {
        stopPressed -> "Stop on the notification"
        battery in 0 until HARD_BATTERY -> "battery $battery % (< $HARD_BATTERY %)"
        else -> null
    }

    class Machine {
        var phase = Phase.IDLE
            private set
        var why: String? = null
            private set
        /** Set when it ended with a hard stop. */
        var hard: String? = null
            private set
        /** The step was still running at [STEP_CAP_MS] (it was cut). */
        var stepCut = false
            private set
        /** The game had not quit by itself within [QUIT_CAP_MS]. */
        var quitTimedOut = false
            private set
        private var startMs = 0L
        private var stepEndMs = -1L
        private var quitStartMs = -1L
        private var gameQuitMs = -1L
        private var stopStartMs = -1L
        private var doneMs = -1L

        val active: Boolean get() = phase != Phase.IDLE && phase != Phase.DONE

        /** Whether a remote [method] (or, for "lab", a new lab job) may start now. */
        fun allows(method: String): Boolean = !active || method in ALLOWED

        /** The person started using the phone. Returns true when this starts a wind-down. */
        fun begin(nowMs: Long, reason: String): Boolean {
            if (active) return false
            phase = Phase.FINISHING; why = reason; hard = null; stepCut = false; quitTimedOut = false
            startMs = nowMs; stepEndMs = -1; quitStartMs = -1; gameQuitMs = -1; stopStartMs = -1; doneMs = -1
            return true
        }

        /** Back to idle after the report was sent, ready for the next job. */
        fun reset() { if (phase == Phase.DONE) phase = Phase.IDLE }

        fun tick(i: Inputs): Action {
            if (!active) return Action.NONE
            hardStopReason(i.battery, i.stopPressed)?.let {
                hard = it; doneMs = i.nowMs; if (stepEndMs < 0) stepEndMs = i.nowMs
                phase = Phase.DONE
                return Action.HARD_STOP
            }
            return when (phase) {
                Phase.FINISHING -> {
                    val cap = i.nowMs - startMs >= STEP_CAP_MS
                    if (i.stepBusy && !cap) return Action.NONE
                    stepCut = i.stepBusy
                    stepEndMs = i.nowMs
                    phase = if (i.sessionRunning && i.gameRunning) Phase.QUITTING else Phase.STOPPING
                    Action.BACKGROUND
                }
                Phase.QUITTING -> {
                    if (quitStartMs < 0) {
                        if (!i.gameRunning || !i.sessionRunning) { phase = Phase.STOPPING; return stopOrDone(i) }
                        quitStartMs = i.nowMs
                        return Action.QUIT_GAME
                    }
                    val gone = !i.gameRunning || !i.sessionRunning
                    if (!gone && i.nowMs - quitStartMs < QUIT_CAP_MS) return Action.NONE
                    if (gone) gameQuitMs = i.nowMs else quitTimedOut = true
                    phase = Phase.STOPPING
                    stopOrDone(i)
                }
                Phase.STOPPING -> stopOrDone(i)
                else -> Action.NONE
            }
        }

        private fun stopOrDone(i: Inputs): Action {
            if (stopStartMs < 0) {
                if (!i.sessionRunning) { phase = Phase.DONE; doneMs = i.nowMs; return Action.REPORT }
                stopStartMs = i.nowMs
                return Action.STOP_SESSION
            }
            if (i.sessionRunning && i.nowMs - stopStartMs < STOP_CAP_MS) return Action.NONE
            phase = Phase.DONE; doneMs = i.nowMs
            return Action.REPORT
        }

        /** Seconds from the first use to each step; -1 for a step that didn't happen. */
        fun timings(): Map<String, Any?> {
            fun s(ms: Long) = if (ms < 0) -1.0 else (ms - startMs) / 1000.0
            return linkedMapOf(
                "why" to why, "step_done_s" to s(stepEndMs), "step_cut" to stepCut,
                "quit_asked_s" to s(quitStartMs), "game_quit_s" to s(gameQuitMs), "quit_timed_out" to quitTimedOut,
                "stop_asked_s" to s(stopStartMs), "done_s" to s(doneMs), "hard_stop" to hard,
            )
        }

        /** One line for the notification and the report. */
        fun line(): String {
            val t = timings()
            fun f(k: String) = (t[k] as Double).let { if (it < 0) "-" else "%.0f s".format(java.util.Locale.US, it) }
            return (if (hard != null) "hard stop ($hard)" else "wound down") + " after ${why ?: "use"}: step ${f("step_done_s")}" +
                (if (stepCut) " (cut at cap)" else "") +
                (if (quitStartMs >= 0) ", game quit ${if (quitTimedOut) "timed out" else f("game_quit_s")}" else "") +
                ", done ${f("done_s")}"
        }
    }
}
