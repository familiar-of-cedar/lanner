package com.droiddeck.launcher.agent

import org.json.JSONObject

/**
 * When a remote command that acts on the phone ([AgentRemote.FRONT_ONLY]) may run now (Cedar's rule, 2026-11-29:
 * "Also allow when no touch in 2 min, but exclude video playing. In pocket or audio playing fine as long as
 * batt > 30% and no interference with audio playing.").
 *
 *  1. Lanner in front (screen on, unlocked): yes (quiet if audio plays, but no battery or session-sound check: the person is in Lanner).
 *  2. Otherwise the phone must be hidden (screen off or locked) or idle: no touch or key for [IDLE_MS]
 *     (timestamps from Lanner's accessibility service, [UserActivity]; without it idle is unknown and this path is shut).
 *  3. With the screen on, no video: a player tagged CONTENT_TYPE_MOVIE, or media playing that isn't tagged music
 *     or speech (we can't tell it from video, so it counts as video).
 *  4. In the pocket (screen off, or proximity near) or audio playing: only above [MIN_BATTERY] %, and the command
 *     runs "quiet": a session it starts has game sound and microphone off (silent sink: no Android audio output,
 *     so no audio focus, ducking or routing change). A running session with sound refuses everything but "stop".
 *  5. Small window (Cedar 11-29 05:39, "It can run in picinpic while I chat w you on zulip"; Setup > Diagnostics >
 *     Remote control > [RemotePip], default on): in use with another app (not idle), instead of refusing, [PIP_METHODS]
 *     may run with the session in picture-in-picture, never full screen. Same rules as 3 and 4: no video, > 30 %
 *     battery, always quiet. "start" opens the session straight into the small window; "input"/"launch" need the
 *     session already floating there (a session hidden in the background isn't brought up: that would take the screen).
 *
 * Pure: [AgentRemote] gathers [Signals]; tests feed numbers.
 */
object RemoteGate {
    const val IDLE_MS = 2 * 60_000L
    const val MIN_BATTERY = 30

    data class Signals(
        val screenOn: Boolean,
        val locked: Boolean,
        val lannerInFront: Boolean,
        /** ms since the last touch or key anywhere; null when unknown (accessibility service off). */
        val idleMs: Long?,
        /** A player tagged as movie, or untagged media while media plays. */
        val videoPlaying: Boolean,
        /** Any media/music stream playing (AudioManager.isMusicActive). */
        val audioPlaying: Boolean,
        /** null when there is no proximity sensor or no reading. */
        val proximityNear: Boolean?,
        /** 0..100, -1 when unknown. */
        val battery: Int,
        /** A Lanner session is running whose sound or microphone is on. */
        val audibleSession: Boolean,
        /** The small-window setting is on and this phone can launch straight into picture-in-picture. */
        val pipAllowed: Boolean = false,
        /** A Lanner session is running and floats in picture-in-picture. */
        val sessionInPip: Boolean = false,
        /** A Lanner session is running. */
        val sessionRunning: Boolean = false,
    )

    /** [pip]: run with the session in picture-in-picture (a start opens it there). */
    data class Decision(val allowed: Boolean, val quiet: Boolean, val reason: String, val pip: Boolean = false) {
        fun json(): JSONObject = JSONObject().put("allowed", allowed).put("quiet", quiet).put("reason", reason).put("pip", pip)
    }

    /** What may run in the small window while the person uses another app (wake/hide/autotest would take the screen). */
    val PIP_METHODS = setOf("start", "input", "launch", "stop")

    fun decide(method: String, s: Signals): Decision {
        if (method !in AgentRemote.FRONT_ONLY) return Decision(true, false, "read-only")
        val audio = s.audioPlaying
        if (s.screenOn && !s.locked && s.lannerInFront) return Decision(true, audio, "Lanner in front") // the person is using Lanner
        val hidden = !s.screenOn || s.locked
        val idle = s.idleMs != null && s.idleMs >= IDLE_MS
        if (!hidden && !idle) {
            val inUse = when (val ms = s.idleMs) {
                null -> "in use with another app and idle time is unknown (turn on Lanner's accessibility service)"
                else -> "in use: touched ${ms / 1000} s ago (needs ${IDLE_MS / 1000} s idle, or the screen off or locked)"
            }
            if (!s.pipAllowed) return no(inUse)
            return smallWindow(method, s)
        }
        if (s.screenOn && s.videoPlaying) return no("video playing")
        val pocket = !s.screenOn || s.proximityNear == true
        val why = if (hidden) (if (!s.screenOn) "screen off" else "locked") else "idle ${s.idleMs!! / 1000} s"
        if (!pocket && !audio) return Decision(true, false, why)
        return quiet(method, s, why + (if (pocket && s.screenOn) ", in pocket" else "") + (if (audio) ", audio playing" else ""))
    }

    private fun quiet(method: String, s: Signals, why: String): Decision {
        if (s.battery !in (MIN_BATTERY + 1)..100) return no(
            if (s.battery < 0) "$why: battery unknown (needs > $MIN_BATTERY %)" else "$why: battery ${s.battery} % (needs > $MIN_BATTERY %)")
        if (s.audibleSession && method != "stop") return no("$why: a Lanner session with sound or microphone is running")
        return Decision(true, true, "$why (quiet)")
    }

    private fun smallWindow(method: String, s: Signals): Decision {
        val why = "in use with another app: small window"
        if (method !in PIP_METHODS) return no("$why: $method would take the screen (only ${PIP_METHODS.joinToString("/")})")
        if (s.videoPlaying) return no("$why: video playing")
        if (method == "start" && s.sessionRunning && !s.sessionInPip) return no("$why: a session is already running in the background")
        if ((method == "input" || method == "launch") && !s.sessionInPip)
            return no(if (s.sessionRunning) "$why: the session is in the background, not in the small window" else "$why: no session in the small window")
        return quiet(method, s, why).let { if (it.allowed) it.copy(pip = true) else it }
    }

    private fun no(reason: String) = Decision(false, false, reason)
}

/** Last touch or key anywhere on the phone, from Lanner's accessibility service ([com.droiddeck.launcher.input.HomeButtonService]). */
object UserActivity {
    /**
     * Events a person's touch makes (clicks, scrolls, typing, touch exploration). Window changes are left out: apps,
     * toasts and our own remote "start"/"hide" make them too.
     */
    const val EVENTS = android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED or
        android.view.accessibility.AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
        android.view.accessibility.AccessibilityEvent.TYPE_VIEW_SCROLLED or
        android.view.accessibility.AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
        android.view.accessibility.AccessibilityEvent.TYPE_TOUCH_INTERACTION_START or
        android.view.accessibility.AccessibilityEvent.TYPE_GESTURE_DETECTION_START
    @Volatile var connected = false
    @Volatile private var lastMs = 0L

    fun touched() { lastMs = android.os.SystemClock.elapsedRealtime() }

    /** null while the service is off (no signal), else ms since the last touch, key or service start. */
    fun idleMs(): Long? = if (!connected) null else android.os.SystemClock.elapsedRealtime() - lastMs
}

/**
 * A remote command run in quiet conditions asks that the session it starts be silent. Read once at session start
 * by SessionService; stale after [VALID_MS] so a later session started by hand isn't silenced.
 */
object RemoteQuiet {
    private const val VALID_MS = 120_000L
    @Volatile private var requestedAt = 0L

    fun request() { requestedAt = android.os.SystemClock.elapsedRealtime() }

    internal fun fresh(requestedAt: Long, now: Long) = requestedAt > 0 && now - requestedAt in 0..VALID_MS

    /** Whether a quiet session was asked for; clears the request. */
    fun take(): Boolean {
        val q = fresh(requestedAt, android.os.SystemClock.elapsedRealtime())
        requestedAt = 0L
        return q
    }
}

/**
 * Setup > Diagnostics > Remote control > "Claude may run in a small window while I use the phone" (default on, Cedar
 * 11-29). [floating]: a session a remote command put in the small window is floating there now; the person's use of
 * other apps then doesn't wind it down (that's the point), but video in front, battery at or under
 * [RemoteGate.MIN_BATTERY] % or closing the small window still do.
 */
object RemotePip {
    private const val PREFS = "agent_remote"
    private const val KEY = "pip"
    private const val VALID_MS = 120_000L
    @Volatile private var requestedAt = 0L
    /** The current session was opened in, or floated to, the small window for a remote command. */
    @Volatile var owned = false

    fun enabled(context: android.content.Context) =
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getBoolean(KEY, true)

    fun setEnabled(context: android.content.Context, on: Boolean) {
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
    }

    /** The setting is on and Android can launch an activity straight into picture-in-picture (API 33+). */
    fun usable(context: android.content.Context) = enabled(context) && android.os.Build.VERSION.SDK_INT >= 33 &&
        com.droiddeck.launcher.session.SessionPipController.supported(context)

    /** A remote start is about to open the session in the small window; read once by the session screen. */
    fun request() { requestedAt = android.os.SystemClock.elapsedRealtime() }

    fun take(): Boolean {
        val q = RemoteQuiet.fresh(requestedAt, android.os.SystemClock.elapsedRealtime())
        requestedAt = 0L
        if (q) owned = true
        return q
    }

    val floating: Boolean get() = owned && com.droiddeck.launcher.session.SessionState.running &&
        com.droiddeck.launcher.session.SessionState.pipActive

    /** Why a floating remote session must wind down after all, or null. Pure. */
    fun mustWindDown(videoPlaying: Boolean, battery: Int): String? = when {
        videoPlaying -> "video playing"
        battery in 0..RemoteGate.MIN_BATTERY -> "battery $battery %"
        else -> null
    }
}
