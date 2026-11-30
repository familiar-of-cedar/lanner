package com.droiddeck.launcher.direct

import android.os.Build
import android.os.Bundle
import android.system.ErrnoException
import android.system.Os
import android.os.SystemClock
import android.widget.Toast
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import com.droiddeck.launcher.input.InputCommand
import com.droiddeck.launcher.input.InputLibraries
import com.droiddeck.launcher.input.InputOutput
import com.droiddeck.launcher.input.InputRole
import com.droiddeck.launcher.input.InputRouter
import com.droiddeck.launcher.input.OnScreenControls
import com.droiddeck.launcher.input.PadBridge
import com.droiddeck.launcher.input.Sts2Pad
import org.godotengine.godot.Godot
import org.godotengine.godot.GodotActivity
import java.io.File

/**
 * Hosts the Direct engine: Godot's own Android activity (one SurfaceView, Vulkan on the system driver) in a process of
 * its own (`:direct`), with Lanner's on-screen pad laid over it. Started only by [DirectLaunchActivity], which has
 * already checked the switch, found the game and built the launch folder; this activity trusts its extras.
 *
 * Everything the engine reads from the environment is set here, before the engine library is initialised by
 * `super.onCreate`: the process is fresh, so nothing has read it yet.
 */
class DirectEngineActivity : GodotActivity() {
    private var bridge: PadBridge? = null
    private var controls: OnScreenControls? = null
    /** Made in onCreate, after the launch environment is set (the joypad number is one of its switches). */
    private lateinit var pad: DirectPad
    private var probe: DirectPadProbeRunner? = null
    private var pacing: DirectPacingHost? = null
    private var saveGuard: DirectSaveGuard.Monitor? = null
    private var saveGuardMode = DirectSaveGuard.Mode.OFF
    @Volatile private var saveGuardStop = false
    private var saveGuardThread: Thread? = null
    private var inputFeel: DirectInputFeel.Listener? = null
    private val buzzGate = DirectInputFeel.BuzzGate()

    override fun onCreate(savedInstanceState: Bundle?) {
        val env = intent.getStringArrayExtra(EXTRA_ENVIRONMENT).orEmpty()
        for (entry in env) {
            val eq = entry.indexOf('=')
            if (eq > 0) Os.setenv(entry.substring(0, eq), entry.substring(eq + 1), true)
        }
        // Mono reaches this library through P/Invoke, which would skip its JNI_OnLoad; loading it here runs it.
        intent.getStringExtra(EXTRA_DOTNET_DIR)?.let { File(it, CRYPTO_LIBRARY) }?.takeIf { it.isFile }?.let { lib ->
            runCatching { System.load(lib.absolutePath) }.onFailure { Log.w(TAG, "could not load ${lib.name}", it) }
        }
        // Mono 9 on Android loads its components by bare name (components.c skips the runtime directory under
        // HOST_ANDROID), which only succeeds when the library is already in the process; without marshal-ilgen the
        // game's first non-blittable marshalling fails. The runtime goes first because the component links to it.
        intent.getStringExtra(EXTRA_DOTNET_DIR)?.let { dir ->
            for (name in listOf(MONO_RUNTIME_LIBRARY, MONO_MARSHAL_COMPONENT)) {
                val lib = File(dir, name)
                if (!lib.isFile) break
                runCatching { System.load(lib.absolutePath) }
                    .onSuccess { Log.i(TAG, "preloaded $name") }
                    .onFailure { Log.w(TAG, "could not preload $name", it) }
            }
        }
        pad = DirectPad(DirectEngine.padDevice(Os.getenv(DirectEngine.ENV_PAD_DEVICE)))
        if (Os.getenv(DirectInputFeel.ENV) == "1") startInputFeelBuzz()
        com.droiddeck.launcher.input.InputEventLog.start(File(filesDir, "direct/logs"),
            com.droiddeck.launcher.session.Experiments.on(this, com.droiddeck.launcher.session.Experiments.INPUT_LOG))
        Log.i(TAG, "starting the engine with ${env.size} environment entries")
        startSaveGuard()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onCreate(savedInstanceState)
        // The frame target (docs/direct/pacing-1.md): the launcher resolved it into the environment; this follows the power state and the thermal headroom.
        pacing = runCatching { DirectPacingHost(this, File(filesDir, "direct/logs").also { it.mkdirs() }).also { it.start() } }
            .onFailure { Log.e(TAG, "frame pacing host not started", it) }.getOrNull()
        if (intent.getBooleanExtra(EXTRA_ON_SCREEN_PAD, true)) addPad(intent.getStringExtra(DirectEngine.EXTRA_APP_ID))
        // The press-to-screen probe (DirectPadProbe): idle until the app's own agent provider sends a request.
        probe = DirectPadProbeRunner(this, pad) { findSurface(window.decorView) }.also { it.register() }
    }

    /** A press the input buffer had to drop is felt, not shown: the assembly sends one datagram per drop to this process. */
    private fun startInputFeelBuzz() {
        runCatching {
            val listener = DirectInputFeel.Listener { drop ->
                if (!buzzGate.allow(SystemClock.uptimeMillis())) return@Listener
                Log.i(TAG, "input buffer dropped ${drop.presses}: ${drop.reason}")
                runOnUiThread {
                    window.decorView.performHapticFeedback(
                        if (Build.VERSION.SDK_INT >= 30) android.view.HapticFeedbackConstants.REJECT else android.view.HapticFeedbackConstants.LONG_PRESS)
                }
            }
            Os.setenv(DirectInputFeel.ENV_PORT, listener.port.toString(), true)
            listener.start()
            inputFeel = listener
        }.onFailure { Log.w(TAG, "input buffer: no buzz on a dropped press", it) }
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        com.droiddeck.launcher.input.InputEventLog.touch(event, window.decorView.width, window.decorView.height)
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        com.droiddeck.launcher.input.InputEventLog.key(event)
        return super.dispatchKeyEvent(event)
    }

    private fun findSurface(root: View): android.view.SurfaceView? {
        if (root is android.view.SurfaceView) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findSurface(root.getChildAt(i))?.let { return it }
        return null
    }

    private fun addPad(appId: String?) {
        val bridge = PadBridge(File(filesDir, "direct/fakeinput")).also { this.bridge = it }
        bridge.setPadSink(pad)
        bridge.setBuiltinPad(true)
        val router = InputRouter(object : InputOutput {
            override fun key(code: Int, down: Boolean) {}
            override fun button(code: Int, down: Boolean) {}
            override fun pointer(dx: Float, dy: Float) {}
            override fun scroll(steps: Int) {}
            override fun command(command: InputCommand) {}
            override fun requestMotion() {}
        })
        bridge.setInputRouter(router)
        val library = Sts2Pad.forGame(InputLibraries.read(this), appId)
        bridge.setInputProfile(library.compileActive())
        val game: View? = findViewById(org.godotengine.godot.R.id.godot_fragment_container)
        controls = OnScreenControls(this, bridge).also { view ->
            view.updateLayout(library.activeLayout(InputRole.PRIMARY))
            view.onTouchMiss = { event -> game?.dispatchTouchEvent(event) }
            addContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    override fun onGodotMainLoopStarted() {
        Log.i(TAG, "engine main loop started")
        pacing?.onMainLoopStarted()
        godot?.runOnRenderThread { pad.connect() }
    }

    // The engine draws nothing while the activity is paused (app in the background, screen off), so the stall watchdog
    // (docs/direct/lab8-build.md) sees "no frame" for as long as that lasts and dumps at 10 s and 30 s. These two lines
    // are what tells a deliberate pause from a hang when reading stall.txt: a dump inside a paused interval is not a hang.
    override fun onPause() {
        Log.i(TAG, "activity paused (frames stop; a stall dump inside this interval is not a hang)")
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        Log.i(TAG, "activity resumed")
    }

    override fun onGodotForceQuit(instance: Godot) {
        Log.i(TAG, "engine asked to quit")
        pacing?.stop()
        finishSaveGuard()
        pad.disconnect()
        super.onGodotForceQuit(instance)
    }

    override fun onDestroy() {
        inputFeel?.close()
        com.droiddeck.launcher.input.InputEventLog.stop()
        probe?.unregister()
        pacing?.stop()
        finishSaveGuard()
        controls?.releaseAll()
        bridge?.stop()
        super.onDestroy()
    }

    /** `android.system.Os.lstat` with the change time (java.nio's unix view is not reliable on Android). */
    private val androidStat = DirectSaveGuard.Stat { f ->
        try {
            val st = Os.lstat(f.path)
            fun ms(sec: Long, nsec: Long) = sec * 1000 + nsec / 1_000_000
            if (Build.VERSION.SDK_INT >= 29) DirectSaveGuard.Entry(st.st_size, ms(st.st_mtim.tv_sec, st.st_mtim.tv_nsec), ms(st.st_ctim.tv_sec, st.st_ctim.tv_nsec))
            else DirectSaveGuard.Entry(st.st_size, st.st_mtime * 1000, st.st_ctime * 1000)
        } catch (_: ErrnoException) {
            null
        }
    }

    /**
     * The save tripwire (DirectSaveGuard, docs/direct/save-time-1.md): list the user folder before the engine starts, compare
     * while it runs and at exit. Warns loudly (log, `logs/save-guard.txt`, a toast); with `DROIDDECK_DIRECT_SAVE_GUARD=abort`
     * it also kills this process, the engine, the moment more than the limit of files in other profiles have changed.
     */
    private fun startSaveGuard() {
        val mode = runCatching { DirectSaveGuard.mode(Os.getenv(DirectSaveGuard.ENV_MODE)) }.getOrElse {
            Log.e(DirectSaveGuard.TAG, "${it.message}; running with the default (warn)"); DirectSaveGuard.Mode.WARN
        }
        if (mode == DirectSaveGuard.Mode.OFF) { Log.w(DirectSaveGuard.TAG, "off (${DirectSaveGuard.ENV_MODE}=off): nothing watches the save folder"); return }
        val max = runCatching { DirectSaveGuard.max(Os.getenv(DirectSaveGuard.ENV_MAX)) }.getOrDefault(DirectSaveGuard.DEFAULT_MAX)
        val root = Os.getenv("DROIDDECK_DIRECT_USER_DIR")?.takeIf { it.isNotEmpty() }?.let { File(it) }
        if (root == null || !root.isDirectory) { Log.w(DirectSaveGuard.TAG, "no user folder to watch (${root ?: "DROIDDECK_DIRECT_USER_DIR unset"})"); return }
        val started = SystemClock.elapsedRealtime()
        val monitor = DirectSaveGuard.Monitor(DirectSaveGuard.snapshot(root, androidStat), max, androidStat)
        saveGuard = monitor
        saveGuardMode = mode
        Log.i(DirectSaveGuard.TAG, "mode ${mode.name.lowercase()}, ${monitor.baselineLine} (took ${SystemClock.elapsedRealtime() - started} ms)")
        saveGuardThread = Thread({
            while (!saveGuardStop) {
                try { Thread.sleep(DirectSaveGuard.pollIntervalMs(SystemClock.elapsedRealtime() - started)) } catch (_: InterruptedException) { break }
                val report = runCatching { monitor.poll() }.getOrNull() ?: continue
                saveGuardAlarm(report)
            }
        }, "direct-save-guard").apply { isDaemon = true; start() }
    }

    private fun saveGuardAlarm(report: DirectSaveGuard.Report) {
        val text = "ALARM: ${report.summary()}\n${report.details()}"
        Log.e(DirectSaveGuard.TAG, text)
        runCatching { File(filesDir, "direct/logs/save-guard.txt").writeText(text + "\n") }
        runOnUiThread { Toast.makeText(this, "Save guard: ${report.foreign.size} save files in profiles you are not playing were changed (adb logcat -s ${DirectSaveGuard.TAG})", Toast.LENGTH_LONG).show() }
        if (saveGuardMode == DirectSaveGuard.Mode.ABORT) {
            Log.e(DirectSaveGuard.TAG, "mode abort: killing the engine process now")
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private fun finishSaveGuard() {
        val monitor = saveGuard ?: return
        saveGuard = null
        saveGuardStop = true
        saveGuardThread?.interrupt()
        val report = runCatching { monitor.finish() }.getOrNull() ?: return
        if (report.exceeded) saveGuardAlarm(report)
        else Log.i(DirectSaveGuard.TAG, "OK at exit: ${report.summary()}")
    }

    companion object {
        private const val TAG = "DirectEngine"
        const val EXTRA_ENVIRONMENT = "direct_environment"
        const val EXTRA_DOTNET_DIR = "direct_dotnet_dir"
        const val EXTRA_ON_SCREEN_PAD = "direct_on_screen_pad"
        private const val CRYPTO_LIBRARY = "libSystem.Security.Cryptography.Native.Android.so"
        private const val MONO_RUNTIME_LIBRARY = "libmonosgen-2.0.so"
        private const val MONO_MARSHAL_COMPONENT = "libmono-component-marshal-ilgen.so"
    }
}
