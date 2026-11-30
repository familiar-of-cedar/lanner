package com.droiddeck.launcher.direct

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import com.droiddeck.launcher.session.GamePacing
import com.droiddeck.launcher.telemetry.HeadroomCache
import java.io.File
import java.util.Locale

/**
 * The activity's half of the frame target (docs/direct/pacing-1.md; the decisions are in [DirectPacing]). It follows the
 * power state (plug and unplug switch Performance and Battery when the profile is `auto`), steps the target down from 120 to 60
 * when Android's thermal headroom forecast says the phone is about to throttle and back up after it has cooled
 * ([GamePacing.Governor], the container path's), tells the engine (JNI) and asks the display for the same rate with the
 * requests the switches left on. Each decision is one line in logcat (tag `DirectPacing`) and in `<files>/direct/logs/pacing.txt`.
 */
class DirectPacingHost(private val activity: Activity, private val logs: File) {
    private val setting = DirectPacing.setting(env(DirectPacing.ENV_PROFILE).let { if (it == "fixed") env(DirectPacing.ENV_TARGET) else it })
    private val performance = DirectPacing.rate(env(DirectPacing.ENV_PERFORMANCE), DirectPacing.ENV_PERFORMANCE, DirectPacing.DEFAULT_PERFORMANCE)
    private val battery = DirectPacing.rate(env(DirectPacing.ENV_BATTERY), DirectPacing.ENV_BATTERY, DirectPacing.DEFAULT_BATTERY)
    private val requests = DirectPacing.requests(env(DirectPacing.ENV_REQUESTS))
    private val strategy = DirectPacing.strategy(env(DirectPacing.ENV_STRATEGY))
    private val compat = DirectPacing.compat(env(DirectPacing.ENV_COMPAT))
    private val thermal = DirectPacing.thermalOn(env(DirectPacing.ENV_THERMAL))

    private var plugged: Boolean? = null
    private var profileTarget: Int? = env(DirectPacing.ENV_TARGET)?.toIntOrNull()?.takeIf { it > 0 }
    private var thermalCap: Int? = null
    private var applied: Int? = null
    private var governor: GamePacing.Governor? = null
    @Volatile private var stopped = false
    private var thread: Thread? = null
    private var surfaceCallback = false
    private val lock = Any()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            onPower(intent.action == Intent.ACTION_POWER_CONNECTED, "charger ${if (intent.action == Intent.ACTION_POWER_CONNECTED) "connected" else "disconnected"}")
        }
    }

    /** Call from onCreate, after the engine's environment is set (the launcher resolved the target into it). */
    fun start() {
        if (profileTarget == null || setting.profile == DirectPacing.Profile.OFF) {
            note("off: no frame target (${DirectPacing.ENV_TARGET}=off), the game's own limit and the display's own choice stay")
            return
        }
        val filter = IntentFilter().apply { addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED) }
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else activity.registerReceiver(receiver, filter)
        val now = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        plugged = DirectPacing.plugged(now?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0)
        synchronized(lock) {
            applied = profileTarget
            rebuildGovernor()
        }
        note("start: ${DirectPacing.line("launch", profileTarget, profileTarget, thermalCap, plugged)}; display requests ${requests}, " +
            "strategy ${if (strategy == 0) "seamless" else "always"}, compat ${if (compat == 0) "default" else "fixed source"}, thermal governor ${if (thermal) "on" else "off"}")
        if (setting.profile == DirectPacing.Profile.AUTO) {
            // the launcher read the power state moments ago; if it changed since, follow it now
            onPower(plugged == true, "power state at start")
        }
        thread = Thread({ thermalLoop() }, "direct-thermal").apply { isDaemon = true; start() }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        thread?.interrupt()
        runCatching { activity.unregisterReceiver(receiver) }
        DirectPacingNative.flushFrameLog()
    }

    /** Engine main loop started: the game's surface exists; (re)make the display requests and keep them across surface changes. */
    fun onMainLoopStarted() {
        val target = synchronized(lock) { applied } ?: return
        activity.runOnUiThread {
            watchSurface(activity.window.decorView)
            applyDisplay(target)
        }
    }

    private fun onPower(nowPlugged: Boolean, why: String) {
        synchronized(lock) {
            plugged = nowPlugged
            if (setting.profile == DirectPacing.Profile.AUTO) {
                profileTarget = DirectPacing.profileTarget(setting, nowPlugged, performance, battery)
                rebuildGovernor()
            }
            apply(why)
        }
    }

    private fun rebuildGovernor() {
        thermalCap = null
        val top = profileTarget
        governor = if (thermal && top != null && DirectPacing.thermalLadder(top, battery).size > 1) DirectPacing.thermalGovernor(top, battery) else null
        governor?.let { note("thermal governor: ladder ${it.ladder.joinToString(" -> ")} fps, down at headroom ${GamePacing.DOWN_AT} for ${GamePacing.DOWN_MS / 1000} s, up at ${GamePacing.UP_AT} for ${GamePacing.UP_MS / 1000} s") }
    }

    /** Works out the target in force; when it changed tells the engine and the display. Hold [lock]. */
    private fun apply(why: String) {
        val eff = DirectPacing.effective(profileTarget, thermalCap) ?: return
        if (eff == applied) return
        applied = eff
        note(DirectPacing.line(why, eff, profileTarget, thermalCap, plugged))
        DirectPacingNative.setTarget(eff)
        activity.runOnUiThread { applyDisplay(eff) }
    }

    private fun thermalLoop() {
        val power = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
        var headroom = Float.NaN
        var headroomMs = 0L
        while (!stopped) {
            try { Thread.sleep(SAMPLE_MS) } catch (_: InterruptedException) { break }
            val gov = synchronized(lock) { governor } ?: continue
            if (power == null || Build.VERSION.SDK_INT < 29) continue
            val now = System.currentTimeMillis()
            val read = if (Build.VERSION.SDK_INT >= 30) HeadroomCache.shared.get { power.getThermalHeadroom(FORECAST_S) } ?: Float.NaN else Float.NaN
            if (!read.isNaN()) { headroom = read; headroomMs = now }
            val recent = if (now - headroomMs <= STALE_MS) headroom else Float.NaN
            val status = power.currentThermalStatus
            val cap = gov.sample(recent, status, now) ?: continue
            synchronized(lock) {
                if (gov !== governor) return@synchronized
                thermalCap = if (cap >= (profileTarget ?: cap)) null else cap
                apply(String.format(Locale.US, "thermal governor, headroom %.2f, status %d", recent, status))
            }
        }
    }

    // ---- the display ---------------------------------------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun applyDisplay(hz: Int) {
        if (!requests.any) return
        val display = activity.windowManager.defaultDisplay
        val modes = display.supportedModes.map { DirectPacing.ModeInfo(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
        val c = display.mode
        val current = DirectPacing.ModeInfo(c.modeId, c.physicalWidth, c.physicalHeight, c.refreshRate)
        val mode = DirectPacing.pickMode(modes, current, hz.toFloat())
        val attrs = activity.window.attributes
        attrs.preferredRefreshRate = if (requests.rate) hz.toFloat() else 0f
        attrs.preferredDisplayModeId = if (requests.mode && mode != null) mode.id else 0
        activity.window.attributes = attrs
        // Android 15: touches raise the panel's rate unless the window says no; at a 60 target that would put the frames back on a 120 Hz grid.
        // (public API of SDK 35; this build's compileSdk is older, hence the reflection)
        val boost = if (Build.VERSION.SDK_INT >= 35) runCatching {
            activity.window.javaClass.getMethod("setFrameRateBoostOnTouchEnabled", Boolean::class.javaPrimitiveType).invoke(activity.window, !requests.touch)
            (!requests.touch).toString()
        }.getOrElse { "not set (${it.javaClass.simpleName})" } else "n/a"
        val voted = requests.surface && voteSurface(activity.window.decorView, hz.toFloat())
        note("display: asked for $hz Hz with ${requests}: preferredRefreshRate ${attrs.preferredRefreshRate}, mode ${attrs.preferredDisplayModeId} " +
            "(${mode?.let { "${it.hz} Hz" } ?: "the panel has no ${hz} Hz mode at ${current.width}x${current.height}"}), touch boost enabled: $boost, " +
            "surface vote ${if (voted) "$hz" else if (requests.surface) "not yet (no valid surface)" else "off"}; the panel is on ${current.hz} Hz, modes ${modes.filter { it.width == current.width && it.height == current.height }.joinToString { "${it.id}:${it.hz}" }}")
    }

    private fun voteSurface(root: View, hz: Float): Boolean {
        if (root is SurfaceView) {
            val surface = root.holder.surface
            if (!surface.isValid) return false
            when {
                Build.VERSION.SDK_INT >= 31 -> surface.setFrameRate(hz, compat, strategy)
                Build.VERSION.SDK_INT >= 30 -> surface.setFrameRate(hz, compat)
                else -> return false
            }
            return true
        }
        if (root is ViewGroup) for (i in 0 until root.childCount) if (voteSurface(root.getChildAt(i), hz)) return true
        return false
    }

    /** The game's SurfaceView gets a new Surface when the activity is stopped and started; the vote is per surface, so it is made again. */
    private fun watchSurface(root: View) {
        if (surfaceCallback) return
        if (root is SurfaceView) {
            surfaceCallback = true
            root.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {}
                override fun surfaceDestroyed(holder: SurfaceHolder) {}
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    val target = synchronized(lock) { applied } ?: return
                    if (requests.surface) voteSurface(root, target.toFloat())
                }
            })
            return
        }
        if (root is ViewGroup) for (i in 0 until root.childCount) watchSurface(root.getChildAt(i))
    }

    private fun note(text: String) {
        Log.i(TAG, text)
        runCatching { File(logs, "pacing.txt").appendText("${System.currentTimeMillis()} ${SystemClock.elapsedRealtime()} $text\n") }
    }

    private fun env(name: String): String? = Os.getenv(name)

    companion object {
        private const val TAG = "DirectPacing"
        private const val SAMPLE_MS = 5_000L
        private const val STALE_MS = 15_000L
        private const val FORECAST_S = 10
    }
}
