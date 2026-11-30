package com.droiddeck.launcher.direct

import android.os.Build
import android.os.Bundle
import android.system.Os
import android.util.Log
import android.view.Surface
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
    private val pad = DirectPad()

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
        Log.i(TAG, "starting the engine with ${env.size} environment entries")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onCreate(savedInstanceState)
        requestedRefreshHz()?.let { requestRefreshRate(it) }
        if (intent.getBooleanExtra(EXTRA_ON_SCREEN_PAD, true)) addPad(intent.getStringExtra(DirectEngine.EXTRA_APP_ID))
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

    private fun requestedRefreshHz(): Float? =
        Os.getenv(ENV_REFRESH_HZ)?.toFloatOrNull()?.takeIf { it > 0f }

    @Suppress("DEPRECATION")
    private fun requestRefreshRate(hz: Float) {
        val mode = windowManager.defaultDisplay.supportedModes.filter { kotlin.math.abs(it.refreshRate - hz) < 0.5f }?.maxByOrNull { it.physicalWidth }
        window.attributes = window.attributes.also {
            it.preferredRefreshRate = hz
            if (mode != null) it.preferredDisplayModeId = mode.modeId
        }
        Log.i(TAG, "asked the window for ${hz} Hz, mode ${mode?.modeId}")
    }

    private fun voteFrameRate(root: View, hz: Float): Boolean {
        if (root is android.view.SurfaceView) {
            if (Build.VERSION.SDK_INT >= 30 && root.holder.surface.isValid) {
                root.holder.surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
                Log.i(TAG, "surface.setFrameRate($hz)")
                return true
            }
            return false
        }
        if (root is ViewGroup) for (i in 0 until root.childCount) if (voteFrameRate(root.getChildAt(i), hz)) return true
        return false
    }

    override fun onGodotMainLoopStarted() {
        Log.i(TAG, "engine main loop started")
        requestedRefreshHz()?.let { hz -> runOnUiThread { voteFrameRate(window.decorView, hz) } }
        godot?.runOnRenderThread { pad.connect() }
    }

    override fun onGodotForceQuit(instance: Godot) {
        Log.i(TAG, "engine asked to quit")
        pad.disconnect()
        super.onGodotForceQuit(instance)
    }

    override fun onDestroy() {
        controls?.releaseAll()
        bridge?.stop()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DirectEngine"
        const val EXTRA_ENVIRONMENT = "direct_environment"
        const val EXTRA_DOTNET_DIR = "direct_dotnet_dir"
        const val EXTRA_ON_SCREEN_PAD = "direct_on_screen_pad"
        const val ENV_REFRESH_HZ = "DROIDDECK_DIRECT_REFRESH_HZ"
        private const val CRYPTO_LIBRARY = "libSystem.Security.Cryptography.Native.Android.so"
        private const val MONO_RUNTIME_LIBRARY = "libmonosgen-2.0.so"
        private const val MONO_MARSHAL_COMPONENT = "libmono-component-marshal-ilgen.so"
    }
}
