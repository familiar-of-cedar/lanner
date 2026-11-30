package com.droiddeck.launcher.session

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log

/**
 * Experiment free-memory-late: a native launch that skipped the free-memory step because memory was not short
 * ([FreeMemory.wantedForGame]) frees memory once, after the game has drawn its first frame and settled, at background
 * priority. The launch keeps its speed (engine up at launch + 3 to 4 s) and the fight gets back some of the 0.3 to
 * 0.45 GB the skipped step used to leave (docs/research/mali-10a-lab-3.md).
 *
 * The step is [FreeMemory.run] as at launch: ask every other package to close, then the balloon if that freed little,
 * with a smaller balloon ([FreeMemory.Limits.LATE]) and the same stop on stall. Before it starts, the game's own
 * loading has to be over: [SETTLE_MS] after the first frame (the menu shows about 20 s after it), and the system's
 * memory pressure has to be quiet ([SOME_AVG10_LIMIT]); otherwise it waits and tries again up to [MAX_TRIES] times and
 * gives up with a logged reason. It never runs when the launch itself ran the step, when the game is gone, or when the
 * session ended.
 *
 * Session.log and the telemetry timeline carry `memory.free_late` events: `armed` (engine started, switch on),
 * `waiting` (pressure not quiet, with the reading), `skipped` (and why) and `run`, followed by the usual
 * `memory.freed` event and DROIDDECK_FREE_MEMORY line with reason=game_late.
 */
internal object LateFreeMemory {
    private const val TAG = "LateFreeMemory"

    const val EVENT = "memory.free_late"
    const val SETTLE_MS = 20_000L
    const val RETRY_MS = 5_000L
    const val MAX_TRIES = 3
    /** Percent of the last 10 s some task waited on memory, over which the game is still loading or paging. */
    const val SOME_AVG10_LIMIT = 5.0
    /** A launch step this recent (or newer than the engine's start) is the step; the late one would repeat it. */
    const val LAUNCH_STEP_WINDOW_MS = 60_000L

    enum class Verdict { RUN, WAIT, SKIP_PRESSURE }

    /** Whether to start now: no reading (no PSI on this device) or a quiet one runs it, a busy one waits, the last try gives up. */
    fun verdict(someAvg10: Double?, tries: Int): Verdict = when {
        someAvg10 == null || someAvg10 <= SOME_AVG10_LIMIT -> Verdict.RUN
        tries + 1 < MAX_TRIES -> Verdict.WAIT
        else -> Verdict.SKIP_PRESSURE
    }

    /** Why this launch gets no late step, or null when it does. */
    fun refusal(freeMemoryOn: Boolean, lateOn: Boolean, native: Boolean, launchStep: FreeMemory.Ran?, armedAt: Long): String? = when {
        !lateOn -> "off"
        !freeMemoryOn -> "free-memory is off"
        !native -> "not the native engine"
        launchStep != null && launchStep.reason == FreeMemory.GAME_EXEC && launchStep.method != "none" &&
            launchStep.at >= armedAt - LAUNCH_STEP_WINDOW_MS ->
            "the launch ran the step (${launchStep.method})"
        else -> null
    }

    /** The collaborators of [run], so the schedule is tested without a device. */
    class Env(
        val now: () -> Long,
        val sleep: (Long) -> Unit,
        val psi: () -> String?,
        val sessionAlive: () -> Boolean,
        val gameRunning: () -> Boolean,
        val launchStep: () -> FreeMemory.Ran?,
        val free: () -> FreeMemory.Result?,
        val record: (String, Map<String, Any?>) -> Unit,
    )

    /** One launch's late step: waits, checks, runs once. Returns what happened ("run", or "skipped: ..."). */
    fun run(env: Env, armedAt: Long, freeMemoryOn: Boolean, lateOn: Boolean, native: Boolean): String {
        fun done(summary: String, fields: Map<String, Any?> = emptyMap()): String {
            env.record(EVENT, mapOf("state" to summary.substringBefore(':')) + fields + ("detail" to summary))
            return summary
        }
        env.sleep(SETTLE_MS)
        var tries = 0
        while (true) {
            if (!env.sessionAlive()) return done("skipped: session ended")
            if (!env.gameRunning()) return done("skipped: game not running")
            val why = refusal(freeMemoryOn, lateOn, native, env.launchStep(), armedAt)
            if (why != null) return done("skipped: $why")
            val some = env.psi()?.let(FreeMemory::parseSomeAvg10)
            when (verdict(some, tries)) {
                Verdict.RUN -> {
                    val result = env.free()
                    return done(if (result == null) "skipped: the step failed" else "run: ${result.method}",
                        mapOf("someAvg10" to some, "tries" to tries + 1, "ms" to result?.ms))
                }
                Verdict.WAIT -> {
                    env.record(EVENT, mapOf("state" to "waiting", "someAvg10" to some, "tries" to tries + 1))
                    tries++
                    env.sleep(RETRY_MS)
                }
                Verdict.SKIP_PRESSURE -> return done("skipped: memory pressure stayed busy", mapOf("someAvg10" to some, "tries" to tries + 1))
            }
        }
    }

    @Volatile private var armedAt = 0L
    @Volatile private var armed = false

    /** A native engine started for this launch (droiddeck-game-env's engine line): the late step is due at its first frame. */
    fun engineStarted(native: Boolean, lateOn: Boolean) {
        armed = native && lateOn
        armedAt = SystemClock.elapsedRealtime()
        if (armed) SessionEvents.record(EVENT, mapOf("state" to "armed"))
    }

    /** The launch's first game frame: schedules the step once for the launch [engineStarted] armed. */
    fun firstFrame(context: Context) {
        if (!armed) return
        armed = false
        val app = context.applicationContext
        val at = armedAt
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            val env = Env(
                now = SystemClock::elapsedRealtime,
                sleep = { ms -> try { Thread.sleep(ms) } catch (e: InterruptedException) { Thread.currentThread().interrupt() } },
                psi = { MemoryPressure.shared.text() },
                sessionAlive = { SessionState.running },
                gameRunning = { com.droiddeck.launcher.telemetry.GamePhase.inGame },
                launchStep = { FreeMemory.lastRan },
                free = {
                    runCatching {
                        FreeMemory.run(app, FreeMemory.GAME_LATE, FreeMemory.GAME_NEED_MB, limits = FreeMemory.Limits.LATE)
                    }.onFailure { Log.w(TAG, "late free memory failed", it) }.getOrNull()
                },
                record = { event, fields -> SessionEvents.record(event, fields) },
            )
            val summary = run(env, at, Experiments.on(app, Experiments.FREE_MEMORY),
                Experiments.on(app, Experiments.FREE_MEMORY_LATE), native = true)
            val line = "droiddeck-late-free-memory: $summary"
            Log.i(TAG, line)
            runCatching { SessionState.logFile?.appendText(line + "\n") }
        }, "free-memory-late").apply { isDaemon = true; start() }
    }
}
