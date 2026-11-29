package com.droiddeck.launcher.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.SessionActivity
import com.droiddeck.launcher.session.AutoTest
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SteamBranch
import com.droiddeck.launcher.telemetry.TelemetryUploadSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Remote control through the person's own telemetry repository: the agent bridge (the same calls
 * tools/droiddeckctl makes over adb) driven from files instead of a cable.
 *
 *     remote/inbox/<id>.json    {"payload": base64 JSON, "sig": base64 ECDSA P-256 / SHA-256 over the payload bytes}
 *                               payload: {"id": "<id>", "expires": <ms>, "method": "...", "arg": null, "request": {...}}
 *     remote/outbox/<id>.json   {"id", "method", "at", "result": {...}}           written here
 *     remote/outbox/<id>.jpg    for "screenshot"
 *
 * A command runs only when its signature checks out against [PUBLIC_KEY], the operator's key compiled
 * into the app (the private half never leaves the operator's side), its id matches its file name, it
 * has not expired and it has not run before. Write access to the repository alone can't run anything.
 * Shell commands are announced in the notification.
 *
 * Off unless the person turns on Setup > Diagnostics > Remote control. While on, a foreground service
 * with a notification polls the inbox (a conditional request; unchanged listings cost no rate limit),
 * every [ACTIVE_MS] for ten minutes after a command and every [IDLE_MS] otherwise. The bridge's own gate
 * still applies: guest shell, native and cdp commands need Setup > Diagnostics > Debugging tools.
 *
 * Methods beyond the bridge's: "start" ({"appId", "branch"} or {"steamUrl"}) opens a session the way
 * the library does; "screenshot" uploads a picture of the session, or with {"what": "ui"} (or when no
 * session is showing) of the app's own windows, on-screen controls included (with the phone locked or its screen
 * off it first wakes the session over the lock screen, as "wake" does); "autotest" runs the queued
 * test; "layout" gets ({"op": "get", "id"}), replaces ({"op": "set", "layout": {...}}) or resets
 * ({"op": "reset"}) the Slay the Spire 2 pad or a "remote.*" layout. The bridge's "ui" drives the app by
 * hand: {"op": "tap"|"swipe", "x"/"fx", "y"/"fy", ...} and {"op": "back"}, never on the Debugging tools switch.
 * "settings.list" / "settings.get" / "settings.set" read and change any setting in [com.droiddeck.launcher.settings.SettingsRegistry]
 * except the Remote control switch and its pairing, which only the phone can change (the owner's kill switch).
 * "update" checks the fork's latest APK now and downloads it; it installs only through the same checks and the
 * system's confirmation on the front screen, or, with Install updates over Wireless debugging on and the phone idle
 * on the charger, over Wireless debugging with no prompt. "hide" goes to the home screen, as pressing Home does. "wake" turns the screen on and shows the running session over
 * the lock screen ("start" does that too), so it renders and can be pictured without unlocking. "ping" answers the read-only [com.droiddeck.launcher.telemetry.DeviceStatus].
 *
 * Second transport, [RemotePairing]: after "Pair with Claude" the same signed commands also come by long poll from the
 * operator's server (apps.comb.chat/lab-api/remote/inbox), answers go to /remote/outbox/<id>. The signature check is the
 * same, so the server can't run anything by itself either. Commands that act on the phone ([FRONT_ONLY]) run only when
 * [RemoteGate] allows (screen off or locked, Lanner in front, or 2 min idle with no video; quiet and > 30 % battery in the
 * pocket or with audio playing), so they never land in whatever else the person is doing.
 */
object AgentRemote {
    private const val TAG = "AgentRemote"
    private const val PREFS = "agent_remote"
    private const val API = "https://api.github.com"
    const val INBOX = "remote/inbox"
    const val OUTBOX = "remote/outbox"
    const val ACTIVE_MS = 5_000L
    const val IDLE_MS = 30_000L
    private const val ACTIVE_FOR_MS = 10 * 60_000L
    private const val MAX_DONE = 400
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    private val SHELL = setOf("guest", "native", "cdp", "override")
    /** Methods that act on the phone: only when [RemoteGate] allows. */
    val FRONT_ONLY = setOf("input", "start", "stop", "launch", "wake", "hide", "autotest")

    /** What [RemoteGate] decides from: the phone's state right now. */
    fun gateSignals(context: Context): RemoteGate.Signals {
        val power = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val screenOn = power.isInteractive
        val playing = audio.isMusicActive
        val video = playing && videoTagged(audio)
        val battery = (context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager)
            .getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY).let { if (it in 0..100) it else -1 }
        val running = com.droiddeck.launcher.session.SessionState.running
        val audible = running && com.droiddeck.launcher.session.SessionState.audible
        return RemoteGate.Signals(screenOn, keyguard.isKeyguardLocked, Front.inFront, UserActivity.idleMs(), video, playing,
            if (screenOn) proximityNear(context) else null, battery, audible,
            pipAllowed = RemotePip.usable(context), sessionInPip = running && com.droiddeck.launcher.session.SessionState.pipActive,
            sessionRunning = running)
    }

    /**
     * While media plays: a player tagged movie, or a media player that is neither music nor speech (untagged:
     * we can't tell it from video). The list can include paused players, so this errs towards "video".
     */
    internal fun videoTagged(audio: android.media.AudioManager): Boolean = runCatching {
        audio.activePlaybackConfigurations.any {
            val a = it.audioAttributes
            a.usage == android.media.AudioAttributes.USAGE_MEDIA && a.contentType != android.media.AudioAttributes.CONTENT_TYPE_MUSIC &&
                a.contentType != android.media.AudioAttributes.CONTENT_TYPE_SPEECH
        }
    }.getOrDefault(true)

    /** One proximity reading (up to 400 ms); null without a sensor or a reading. */
    private fun proximityNear(context: Context): Boolean? {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager
        val sensor = sm.getDefaultSensor(android.hardware.Sensor.TYPE_PROXIMITY) ?: return null
        val latch = java.util.concurrent.CountDownLatch(1)
        var near: Boolean? = null
        val listener = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(e: android.hardware.SensorEvent) { near = e.values[0] < sensor.maximumRange; latch.countDown() }
            override fun onAccuracyChanged(s: android.hardware.Sensor?, a: Int) = Unit
        }
        val thread = android.os.HandlerThread("remote-proximity").apply { start() }
        try {
            if (!sm.registerListener(listener, sensor, android.hardware.SensorManager.SENSOR_DELAY_FASTEST, android.os.Handler(thread.looper))) return null
            latch.await(400, java.util.concurrent.TimeUnit.MILLISECONDS)
        } finally {
            sm.unregisterListener(listener)
            thread.quitSafely()
        }
        return near
    }

    /** Counts Lanner's resumed activities, so a command can tell whether Lanner is in front. */
    object Front : android.app.Application.ActivityLifecycleCallbacks {
        @Volatile private var resumed = 0
        val inFront: Boolean get() = resumed > 0
        override fun onActivityResumed(activity: android.app.Activity) { resumed++ }
        override fun onActivityPaused(activity: android.app.Activity) { if (resumed > 0) resumed-- }
        /** Session screens alive (created, not destroyed): a start into the small window can't reuse one without taking the screen. */
        @Volatile var sessionScreens = 0
            private set
        override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: Bundle?) { if (activity is SessionActivity) sessionScreens++ }
        override fun onActivityStarted(activity: android.app.Activity) = Unit
        override fun onActivityStopped(activity: android.app.Activity) = Unit
        override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: android.app.Activity) { if (activity is SessionActivity && sessionScreens > 0) sessionScreens-- }
    }
    /** On a remote start: open the session in the small window ([RemotePip]). */
    const val EXTRA_PIP = "com.droiddeck.launcher.REMOTE_PIP"
    const val PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEMT+65aqf0U2FwtVFb6Rr0pw4nM7fWkxesQZKimBdLXPwcyQan9OunMKPMW2T+Vts9GlRcjw3HFmBgClRskoUnA=="

    /** Notification text updater, set by the running service. */
    @Volatile internal var announce: ((String) -> Unit)? = null
    @Volatile internal var noticeRefresh: (() -> Unit)? = null

    /** Redraws the notification, e.g. after Debugging tools changed, so its standing line is current. */
    fun refreshNotice(context: Context) { noticeRefresh?.invoke() }

    /** The command inside a signed file, or why it was refused. */
    internal fun unseal(file: JSONObject, id: String, nowMs: Long, key: String = PUBLIC_KEY): Pair<JSONObject?, String?> {
        val payload = runCatching { Base64.decode(file.optString("payload"), Base64.DEFAULT) }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: return null to "no payload"
        val sig = runCatching { Base64.decode(file.optString("sig"), Base64.DEFAULT) }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: return null to "no signature"
        val ok = runCatching {
            val pub = java.security.KeyFactory.getInstance("EC")
                .generatePublic(java.security.spec.X509EncodedKeySpec(Base64.decode(key, Base64.DEFAULT)))
            java.security.Signature.getInstance("SHA256withECDSA").run { initVerify(pub); update(payload); verify(sig) }
        }.getOrDefault(false)
        if (!ok) return null to "bad signature"
        val command = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return null to "payload is not JSON"
        if (command.optString("id") != id) return null to "id does not match the file name"
        if (command.optLong("expires", 0L) < nowMs) return null to "expired"
        return command to null
    }

    /** Set by the session screen while it shows, so "screenshot" can copy its pixels. */
    @Volatile var capture: ((File, (Boolean) -> Unit) -> Unit)? = null

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean("enabled", false)

    /** Whether a remote-control switch was ever set (by the person or by [RemoteOnboarding]). */
    fun hasChoice(context: Context): Boolean = prefs(context).contains("enabled")

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("enabled", on).apply()
        if (on) start(context) else context.stopService(Intent(context, AgentRemoteService::class.java))
    }

    /** A transport to take commands from: the telemetry repository, or the paired server. */
    fun reachable(context: Context): Boolean = TelemetryUploadSettings.active(context) || RemotePairing.paired(context)

    fun start(context: Context) {
        if (!enabled(context) || !reachable(context)) return
        runCatching {
            val intent = Intent(context, AgentRemoteService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }.onFailure { Log.w(TAG, "remote control not started: ${it.message}") }
    }

    fun lastResult(context: Context): String? = prefs(context).getString("last", null)

    internal fun idFromName(name: String): String? =
        name.takeIf { it.endsWith(".json") }?.removeSuffix(".json")?.takeIf { ID.matches(it) }

    /** Command files to run, oldest name first, minus the ones already done. */
    internal fun pending(listing: JSONArray, done: Set<String>): List<Pair<String, String>> =
        (0 until listing.length()).mapNotNull { i ->
            val item = listing.optJSONObject(i) ?: return@mapNotNull null
            val id = idFromName(item.optString("name")) ?: return@mapNotNull null
            if (id in done || item.optString("type") != "file") null else id to item.optString("sha")
        }.sortedBy { it.first }

    // ---- one poll ----

    private var etag: String? = null

    /** Returns true when a command ran. */
    fun pollOnce(context: Context): Boolean {
        val token = TelemetryUploadSettings.token(context) ?: return false
        val repo = TelemetryUploadSettings.repo(context)
        val conn = connect("$API/repos/$repo/contents/$INBOX", token, "GET")
        etag?.let { conn.setRequestProperty("If-None-Match", it) }
        val listing = try {
            when (conn.responseCode) {
                304, 404 -> return false
                200 -> {
                    etag = conn.getHeaderField("ETag")
                    JSONArray(conn.inputStream.use { String(it.readBytes(), Charsets.UTF_8) })
                }
                else -> return false
            }
        } finally { conn.disconnect() }
        val done = doneSet(context)
        var ran = false
        for ((id, sha) in pending(listing, done)) {
            val file = runCatching { JSONObject(raw(repo, token, "$INBOX/$id.json") ?: return@runCatching null) }.getOrNull()
            val out = handle(context, id, file) { name, bytes -> put(repo, token, "$OUTBOX/$name", bytes, "lanner remote: $name") in 200..201 }
            put(repo, token, "$OUTBOX/$id.json", out.toString(2).toByteArray(Charsets.UTF_8), "lanner remote: result $id")
            delete(repo, token, "$INBOX/$id.json", sha, "lanner remote: ran $id")
            ran = true
        }
        return ran
    }

    /** Checks and runs one command file from either transport; [upload] stores a picture next to the answer. */
    @Synchronized
    internal fun handle(context: Context, id: String, file: JSONObject?, upload: (String, ByteArray) -> Boolean): JSONObject {
        val already = id in doneSet(context)
        markDone(context, id)
        val (command, refused) = when {
            already -> null to "already ran"
            file == null -> null to "not JSON"
            else -> unseal(file, id, System.currentTimeMillis())
        }
        val result = if (command == null) err("REFUSED", refused ?: "refused") else run(context, id, command, upload)
        prefs(context).edit().putString("last", "$id ${command?.optString("method")} ok=${result.optBoolean("ok")}")
            .putLong("last_at", System.currentTimeMillis()).apply()
        return JSONObject().put("id", id).put("method", command?.optString("method"))
            .put("at", System.currentTimeMillis()).put("result", result)
    }

    private fun run(context: Context, id: String, command: JSONObject, upload: (String, ByteArray) -> Boolean): JSONObject {
        val method = command.optString("method")
        val request = command.optJSONObject("request") ?: JSONObject()
        // The person started using the phone during a remote job: only state, screenshot and stop until it has wound down.
        if (RemoteWindDown.active && !RemoteWindDown.allows(method) && !method.startsWith("settings."))
            return err("WINDING_DOWN", "$method not now: the phone is in use, winding down (only ${WindDown.ALLOWED.joinToString("/")})")
        val windingStop = RemoteWindDown.active && method == "stop"
        var pipStart = false
        if (method in FRONT_ONLY && !windingStop) {
            val gate = RemoteGate.decide(method, gateSignals(context))
            if (!gate.allowed) return err("NOT_NOW", "$method not now: ${gate.reason}").put("gate", gate.json())
            if (gate.quiet && (method == "start" || method == "autotest")) RemoteQuiet.request()
            if (gate.pip && method == "start") {
                if (Front.sessionScreens > 0) return err("NOT_NOW", "start not now: a session screen is still open in the background " +
                    "(opening it would take the screen)").put("gate", gate.json())
                RemotePip.request()
                pipStart = true
            }
            // Driving a session already in the small window (even one the person floated) makes it ours there.
            if (gate.pip && (method == "input" || method == "launch")) RemotePip.owned = true
            // Acting while the person isn't in Lanner makes this a remote job: their use of the phone winds it down.
            if (gate.reason != "Lanner in front" && method != "stop" && method != "hide") RemoteWindDown.remoteOwned = true
        }
        if (method == "start" || method == "wake" || method == "hide" || method == "autotest") RemoteWindDown.selfAction()
        // A remote driver is a player: no idle frame cap or idle stop while commands come in.
        if (method != "ping" && method != "state" && method != "logs" && method != "update") com.droiddeck.launcher.session.SessionState.input()
        if (method in SHELL) announce?.invoke(context.getString(R.string.remote_notification_shell,
            java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date())))
        if (method in FRONT_ONLY) RemoteWindDown.busy = method
        return try {
            when (method) {
                "ping" -> com.droiddeck.launcher.telemetry.DeviceStatus.json(context).put("ok", true)
                    .put("gate", RemoteGate.decide("start", gateSignals(context)).json())
                    .put("smallWindow", JSONObject().put("setting", RemotePip.enabled(context)).put("usable", RemotePip.usable(context))
                        .put("floating", RemotePip.floating).put("inPip", com.droiddeck.launcher.session.SessionState.pipActive))
                    .put("windDown", JSONObject().put("active", RemoteWindDown.active)
                        .put("phase", RemoteWindDown.machine.phase.name.lowercase()).put("why", RemoteWindDown.machine.why)
                        .put("last", RemoteWindDown.lastReport))
                "stop" -> if (windingStop) { SessionService.stop(context); JSONObject().put("ok", true).put("windingDown", true) }
                    else bridge(context, method, command, request)
                "update" -> com.droiddeck.launcher.update.SelfUpdate.remoteUpdate(context)
                "start" -> startSession(context, request, pipStart)
                "wake" -> wake(context)
                "hide" -> hide(context)
                "autotest" -> {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    var message = ""
                    AutoTest.runNow(context) { message = it; latch.countDown() }
                    latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
                    JSONObject().put("ok", true).put("message", message)
                }
                // Winding down: never wake the session to the front for a picture; the app's own windows only.
                "screenshot" -> if (request.optString("what") == "ui" || RemoteWindDown.active) uiShot(id, upload)
                    else screenshot(context, id, upload).let { if (it.optBoolean("ok") || request.optString("what") == "session") it else uiShot(id, upload) }
                "layout" -> layout(context, request)
                "settings.list", "settings.get", "settings.set" -> com.droiddeck.launcher.settings.RemoteSettings.handle(context, method, request)
                "deviceid" -> RemoteOnboarding.identity(context) ?: err("NO_ID", "this device has no usable ANDROID_ID")
                else -> bridge(context, method, command, request)
            }
        } catch (e: Exception) {
            err("COMMAND_FAILED", "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            if (method in FRONT_ONLY) RemoteWindDown.busy = null
        }
    }

    /** The agent bridge's own methods, as droiddeckctl calls them over adb. */
    private fun bridge(context: Context, method: String, command: JSONObject, request: JSONObject): JSONObject {
        val extras = Bundle().apply { putString(AgentBridgeProvider.EXTRA_REQUEST,
            Base64.encodeToString(request.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)) }
        val json = context.contentResolver.call("${context.packageName}.agent", method,
            command.optString("arg").takeIf { command.has("arg") && !command.isNull("arg") }, extras)
            ?.getString(AgentBridgeProvider.RESULT_JSON)
        return if (json == null) err("NO_RESPONSE", "no response") else JSONObject(json)
    }

    private fun startSession(context: Context, request: JSONObject, pip: Boolean = false): JSONObject {
        val appId = request.optInt("appId", 0)
        val url = request.optString("steamUrl").takeIf { it.startsWith("steam://") }
            ?: if (appId > 0) "steam://rungameid/$appId" else null
        if (appId > 0) SteamBranch.request(context, appId, request.optString("branch", SteamBranch.BETA))
        val intent = Intent(context, SessionActivity::class.java)
            .setAction(SessionService.ACTION_AGENT_START)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(SessionService.EXTRA_MODE, SessionService.MODE_STEAM)
            .putExtra(SessionService.EXTRA_REMOTE, true)
        url?.let { intent.putExtra(SessionService.EXTRA_STEAM_URL, it) }
        if (!pip) {
            context.startActivity(intent)
            return JSONObject().put("ok", true).put("steamUrl", url)
        }
        // Straight into picture-in-picture: the person's app keeps the screen and the focus (Android 13+).
        intent.putExtra(EXTRA_PIP, true)
        val params = android.app.PictureInPictureParams.Builder().setAspectRatio(android.util.Rational(16, 9)).build()
        context.startActivity(intent, android.app.ActivityOptions.makeLaunchIntoPip(params).toBundle())
        val until = SystemClock.elapsedRealtime() + 5_000
        while (!com.droiddeck.launcher.session.SessionState.pipActive && SystemClock.elapsedRealtime() < until) Thread.sleep(100)
        return JSONObject().put("ok", true).put("steamUrl", url).put("pip", com.droiddeck.launcher.session.SessionState.pipActive)
    }

    /** Whether the screen is off or the lock screen is up, so the session's surface is not drawn. */
    private fun hidden(context: Context): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
        return !power.isInteractive || keyguard.isKeyguardLocked
    }

    /** Brings the running session to the front over the lock screen with the screen on. */
    private fun wake(context: Context): JSONObject {
        if (!com.droiddeck.launcher.session.SessionState.running) return err("NO_SESSION", "no session is running")
        val wasHidden = hidden(context)
        context.startActivity(Intent(context, SessionActivity::class.java)
            .setAction(SessionService.ACTION_REMOTE_WAKE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        val power = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val until = System.currentTimeMillis() + 5_000
        while (!power.isInteractive && System.currentTimeMillis() < until) Thread.sleep(100)
        if (wasHidden) Thread.sleep(1_500) // the surface draws again a moment after the screen comes on
        return JSONObject().put("ok", power.isInteractive).put("wasHidden", wasHidden).put("interactive", power.isInteractive)
    }

    /** Goes to the home screen, as the player pressing Home does, so a test can hide the session and see it freeze. */
    private fun hide(context: Context): JSONObject {
        context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return JSONObject().put("ok", true).put("running", com.droiddeck.launcher.session.SessionState.running)
    }

    private fun screenshot(context: Context, id: String, upload: (String, ByteArray) -> Boolean): JSONObject {
        if (com.droiddeck.launcher.session.SessionState.running && hidden(context)) wake(context)
        val take = capture ?: return err("NO_SESSION_SCREEN", "the session screen is not showing")
        val dir = File(context.cacheDir, "remote-shot").apply { mkdirs() }
        File(dir, com.droiddeck.launcher.session.SessionScreenshot.FILE).delete()
        val latch = java.util.concurrent.CountDownLatch(1)
        var ok = false
        android.os.Handler(android.os.Looper.getMainLooper()).post { take(dir) { ok = it; latch.countDown() } }
        latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
        val file = File(dir, com.droiddeck.launcher.session.SessionScreenshot.FILE)
        if (!ok || !file.isFile) return err("SCREENSHOT_FAILED", "no picture")
        val sent = upload("$id.jpg", file.readBytes())
        return JSONObject().put("ok", sent).put("path", "$OUTBOX/$id.jpg").put("bytes", file.length())
    }

    private fun uiShot(id: String, upload: (String, ByteArray) -> Boolean): JSONObject {
        val bytes = AgentUi.picture()
        val ok = upload("$id.jpg", bytes)
        return JSONObject().put("ok", ok).put("what", "ui").put("path", "$OUTBOX/$id.jpg").put("bytes", bytes.size)
    }

    private fun layout(context: Context, request: JSONObject): JSONObject {
        val libraries = com.droiddeck.launcher.input.InputLibraries
        val pad = com.droiddeck.launcher.input.Sts2Pad
        val stored = when (val op = request.optString("op", "get")) {
            "get" -> {
                val wanted = request.optString("id", pad.LAYOUT)
                libraries.read(context).layouts.firstOrNull { it.id == wanted } ?: return err("NO_SUCH_LAYOUT", "no layout $wanted")
            }
            "set" -> libraries.putRemoteLayout(context, request.optJSONObject("layout") ?: return err("INVALID_REQUEST", "give layout"))
            "reset" -> libraries.putRemoteLayout(context, libraries.encodeLayout(pad.layout()))
            else -> return err("INVALID_REQUEST", "layout op '$op' is not get, set or reset")
        }
        return JSONObject().put("ok", true).put("layout", libraries.encodeLayout(stored))
    }

    // ---- GitHub contents API ----

    private fun connect(url: String, token: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("User-Agent", "kestrel-telemetry")
        }

    private fun raw(repo: String, token: String, path: String): String? {
        val conn = connect("$API/repos/$repo/contents/$path", token, "GET")
        conn.setRequestProperty("Accept", "application/vnd.github.raw+json")
        return try {
            if (conn.responseCode != 200) null
            else conn.inputStream.use { it.readBytes() }.takeIf { it.size <= AgentAccess.MAX_REQUEST_CHARS }?.toString(Charsets.UTF_8)
        } finally { conn.disconnect() }
    }

    private fun put(repo: String, token: String, path: String, body: ByteArray, message: String): Int {
        val conn = connect("$API/repos/$repo/contents/$path", token, "PUT")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        val payload = JSONObject().put("message", message).put("content", Base64.encodeToString(body, Base64.NO_WRAP))
        return try {
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } catch (e: Exception) { -1 } finally { conn.disconnect() }
    }

    private fun delete(repo: String, token: String, path: String, sha: String, message: String): Int {
        val conn = connect("$API/repos/$repo/contents/$path", token, "DELETE")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        return try {
            conn.outputStream.use { it.write(JSONObject().put("message", message).put("sha", sha).toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } catch (e: Exception) { -1 } finally { conn.disconnect() }
    }

    internal fun err(code: String, message: String) =
        JSONObject().put("ok", false).put("error", JSONObject().put("code", code).put("message", message))

    private fun doneSet(context: Context): Set<String> =
        prefs(context).getString("done", "")!!.split(' ').filter { it.isNotEmpty() }.toSet()

    private fun markDone(context: Context, id: String) {
        val list = prefs(context).getString("done", "")!!.split(' ').filter { it.isNotEmpty() } + id
        prefs(context).edit().putString("done", list.takeLast(MAX_DONE).joinToString(" ")).commit()
    }

    // ---- loop ----

    internal fun loop(context: Context, running: () -> Boolean) {
        var activeUntil = 0L
        while (running()) {
            if (!TelemetryUploadSettings.active(context)) {
                try { Thread.sleep(IDLE_MS) } catch (_: InterruptedException) { return }
                continue
            }
            val ran = runCatching { pollOnce(context) }
                .onFailure { Log.i(TAG, "poll failed: ${it.javaClass.simpleName}") }.getOrDefault(false)
            val now = SystemClock.elapsedRealtime()
            if (ran) activeUntil = now + ACTIVE_FOR_MS
            try { Thread.sleep(if (now < activeUntil) ACTIVE_MS else IDLE_MS) } catch (_: InterruptedException) { return }
        }
    }
}

class AgentRemoteService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null
    private var serverWorker: Thread? = null
    private var windWorker: Thread? = null
    private var lastText: String? = null
    /** Screen on / unlock count as use for [RemoteGate]'s idle clock (the accessibility service doesn't see the power key). */
    private var screenReceiver: android.content.BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.remote_channel), NotificationManager.IMPORTANCE_MIN))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, com.droiddeck.launcher.FrontEndActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, AgentRemoteService::class.java).setAction(ACTION_HARD_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        fun note(text: String?) = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_session)
            .setContentTitle(getString(R.string.remote_notification))
            .apply {
                // Debugging tools (a guest shell) stay announced for as long as they are on.
                val line = listOfNotNull(
                    if (AgentAccess.commandsEnabled(this@AgentRemoteService)) getString(R.string.remote_notification_debugging) else null, text,
                ).joinToString(" · ")
                if (line.isNotEmpty()) setContentText(line)
            }
            // Stop: everything remote (a remote session, a lab job, a wind-down) stops at once.
            .addAction(Notification.Action.Builder(null, getString(R.string.remote_notification_stop), stop).build())
            .setContentIntent(open).setOngoing(true).build()
        if (intent?.action == ACTION_HARD_STOP) {
            Log.i("AgentRemote", "Stop on the remote-control notification")
            RemoteWindDown.pressStop()
            if (running) return START_STICKY
        }
        startForeground(NOTIFICATION, note(lastText))
        AgentRemote.announce = { text -> lastText = text; runCatching { manager?.notify(NOTIFICATION, note(text)) } }
        AgentRemote.noticeRefresh = { runCatching { manager?.notify(NOTIFICATION, note(lastText)) } }
        if (!AgentRemote.enabled(this) || !AgentRemote.reachable(this)) { stopSelf(); return START_NOT_STICKY }
        running = true
        if (screenReceiver == null) screenReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                UserActivity.touched()
                if (i?.action == Intent.ACTION_USER_PRESENT) RemoteWindDown.used("unlock")
            }
        }.also { registerReceiver(it, android.content.IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_USER_PRESENT) }) }
        if (worker?.isAlive != true) {
            worker = Thread({ AgentRemote.loop(applicationContext) { running } }, "agent-remote").apply { start() }
        }
        if (windWorker?.isAlive != true) {
            windWorker = Thread({
                while (running) {
                    runCatching { RemoteWindDown.tick(applicationContext) { AgentRemote.announce?.invoke(it) } }
                        .onFailure { Log.w("AgentRemote", "wind-down tick: $it") }
                    try { Thread.sleep(RemoteWindDown.TICK_MS) } catch (_: InterruptedException) { break }
                }
            }, "remote-wind-down").apply { start() }
        }
        if (serverWorker?.isAlive != true) {
            serverWorker = Thread({ RemotePairing.loop(applicationContext) { running } }, "agent-remote-server").apply { start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
        AgentRemote.announce = null
        AgentRemote.noticeRefresh = null
        worker?.interrupt()
        serverWorker?.interrupt()
        windWorker?.interrupt()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "remote"
        private const val NOTIFICATION = 0x4b7e59
        const val ACTION_HARD_STOP = "com.droiddeck.launcher.REMOTE_HARD_STOP"
    }
}
