package com.droiddeck.launcher.agent

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.session.SteamGameProcess
import org.json.JSONObject

/**
 * Runs [WindDown] for a remote job: a session a remote command started or drove while the person wasn't in Lanner, or
 * a remote command still running. [AgentRemoteService] calls [tick] every [TICK_MS].
 *
 * "Using the phone" = unlock (ACTION_USER_PRESENT), a touch or key anywhere but Lanner, or another app's window coming
 * to the front (Lanner's accessibility service, [UserActivity]). The screen merely turning on doesn't count (our own
 * "wake" and "start" do that), nor window changes within [SELF_MS] of our own start/wake/hide.
 */
object RemoteWindDown {
    private const val TAG = "RemoteWindDown"
    const val TICK_MS = 500L
    const val SELF_MS = 8_000L
    private const val STOP_PRESSED_MS = 30_000L

    val machine = WindDown.Machine()

    /** Method of the remote command acting on the phone right now, or null. */
    @Volatile var busy: String? = null
    /** A remote command acted on the phone while the person wasn't in Lanner; cleared when the session ends. */
    @Volatile var remoteOwned = false
    @Volatile private var selfUntil = 0L
    @Volatile private var useAt = 0L
    @Volatile private var useWhy: String? = null
    @Volatile private var stopPressedAt = 0L
    /** Last wind-down line, for ping and the notification. */
    @Volatile var lastReport: JSONObject? = null

    val active: Boolean get() = machine.active

    /** Stop on the remote-control notification: everything remote (session, lab job) stops at once. */
    val stopPressed: Boolean get() = stopPressedAt > 0 && SystemClock.elapsedRealtime() - stopPressedAt < STOP_PRESSED_MS

    fun pressStop() { stopPressedAt = SystemClock.elapsedRealtime() }

    /** Our own start/wake/hide is about to change windows or turn the screen on: not the person. */
    fun selfAction() { selfUntil = SystemClock.elapsedRealtime() + SELF_MS }

    /** From [UserActivity]: [window] for another app coming to the front, else a touch, key or unlock. */
    fun used(why: String, window: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (window && now < selfUntil) return
        useAt = now
        useWhy = why
    }

    fun allows(method: String): Boolean = machine.allows(method)

    private fun jobRunning() = busy != null || (remoteOwned && SessionState.running)

    private var notedAt = 0L

    fun tick(context: Context, announce: (String) -> Unit) {
        val now = SystemClock.elapsedRealtime()
        if (!SessionState.running && busy == null && !active) remoteOwned = false
        if (!active) {
            if (stopPressed && SessionState.running && remoteOwned) {
                Log.i(TAG, "Stop on the notification: stopping the remote session at once")
                SessionService.stop(context)
                stopPressedAt = 0
                return
            }
            // Floating in the small window (RemotePip): using other apps is expected; only video, low battery or
            // closing the window (onStop, after which it no longer floats) wind it down.
            if (RemotePip.floating) {
                notedAt = useAt
                if (now - pipCheckedAt < PIP_CHECK_MS) return
                pipCheckedAt = now
                val audio = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                val screenOn = (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
                val why = RemotePip.mustWindDown(screenOn && audio.isMusicActive && AgentRemote.videoTagged(audio), battery(context))
                    ?: return
                begin(now, "small window: $why", announce)
                return
            }
            val at = useAt
            if (at <= notedAt) return
            notedAt = at
            if (!jobRunning()) return
            begin(now, useWhy ?: "use", announce)
            return
        }
        val battery = battery(context)
        val action = machine.tick(WindDown.Inputs(now, busy != null, battery, SessionState.running,
            SessionState.running && SteamGameProcess.running(), stopPressed))
        when (action) {
            WindDown.Action.NONE -> Unit
            WindDown.Action.BACKGROUND -> {
                Log.i(TAG, "step done: session to background priority")
                if (SessionState.running) SessionService.windDownBackground(context)
                announce("Winding down: in the background")
            }
            WindDown.Action.QUIT_GAME -> {
                val sent = GameQuit.ask()
                Log.i(TAG, "asking the game to quit through its own quit path: ${if (sent) "sent" else "no input path"}")
                announce("Winding down: asking the game to save and quit")
            }
            WindDown.Action.STOP_SESSION -> {
                Log.i(TAG, "stopping the session cleanly")
                SessionService.stop(context)
                announce("Winding down: stopping the session")
            }
            WindDown.Action.HARD_STOP -> {
                Log.i(TAG, "hard stop: ${machine.hard}")
                SessionService.stop(context)
                stopPressedAt = 0
                report(context, announce)
            }
            WindDown.Action.REPORT -> report(context, announce)
        }
    }

    private fun begin(now: Long, why: String, announce: (String) -> Unit) {
        machine.begin(now, why)
        SessionState.windingDown = true
        Log.i(TAG, "winding down: $why")
        announce("Winding down ($why): finishing the current step")
    }

    private fun battery(context: Context) = (context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager)
        .getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY).let { if (it in 0..100) it else -1 }

    private const val PIP_CHECK_MS = 5_000L
    private var pipCheckedAt = 0L

    private fun report(context: Context, announce: (String) -> Unit) {
        val json = JSONObject(machine.timings()).put("line", machine.line())
        lastReport = json
        SessionState.windingDown = false
        remoteOwned = false
        machine.reset()
        Log.i(TAG, json.optString("line"))
        announce(json.optString("line"))
        RemotePairing.bearer(context)?.let { token ->
            Thread({
                runCatching {
                    val body = JSONObject().put("state", "wound-down").put("build", com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT.take(7))
                        .put("battery", (context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager)
                            .getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY))
                        .put("source", "remote").put("wind_down", json)
                    RemotePairing.call("POST", "/lab/state", token, body.toString().toByteArray(Charsets.UTF_8), "application/json")
                }.onFailure { Log.i(TAG, "wound-down report not sent: ${it.javaClass.simpleName}") }
            }, "wind-down-report").start()
        }
    }
}

/**
 * Asks the running game to quit the way the game itself does when its window is closed (Alt+F4 → the window's close
 * request → the game's own quit handler, which saves first). Nothing is killed here: [WindDown] waits up to
 * [WindDown.QUIT_CAP_MS] for the game to exit by itself, then stops the session the normal clean way.
 *
 * Per-game menu routes (e.g. Slay the Spire 2's Escape → Save & Quit taps) can go in [routes] once their positions are
 * measured on the phone; none is measured yet.
 */
object GameQuit {
    private const val KEY_LEFTALT = 56
    private const val KEY_F4 = 62

    /** appId → (key code, modifiers) presses, in order. */
    private val routes: Map<String, List<Pair<Int, List<Int>>>> = emptyMap()
    private val default = listOf(KEY_F4 to listOf(KEY_LEFTALT))

    fun ask(): Boolean {
        if (!SessionState.running || !SessionState.firstFrameSeen) return false
        val steps = routes[SessionState.gameId.orEmpty()] ?: default
        return runCatching {
            for ((key, mods) in steps) {
                mods.forEach { com.droiddeck.launcher.wayland.WaylandCompositor.nativeSendKey(it, 1) }
                com.droiddeck.launcher.wayland.WaylandCompositor.nativeSendKey(key, 1)
                Thread.sleep(60)
                com.droiddeck.launcher.wayland.WaylandCompositor.nativeSendKey(key, 0)
                mods.asReversed().forEach { com.droiddeck.launcher.wayland.WaylandCompositor.nativeSendKey(it, 0) }
                Thread.sleep(400)
            }
            true
        }.getOrDefault(false)
    }
}
