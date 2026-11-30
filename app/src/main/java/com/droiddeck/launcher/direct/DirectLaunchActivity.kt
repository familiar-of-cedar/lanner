package com.droiddeck.launcher.direct

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import com.droiddeck.launcher.BuildConfig
import java.io.File
import java.util.zip.ZipInputStream

/**
 * The way into Lanner Direct: checks the experiment switch, finds the game, unpacks the kit, builds the launch folder
 * and then starts the engine's own activity in its own process. Runs in the app's main process and has no engine code.
 *
 * Exported for the lab behind `android.permission.DUMP` (the ADB shell has it, other apps do not), as
 * AgentStartActivity is:
 *
 *     adb shell am start -n <package>/com.droiddeck.launcher.direct.DirectLaunchActivity \
 *         --es direct_app_id 2868840 --es direct_args "--max-fps 60" --es direct_env "DROIDDECK_DIRECT_SWAPPY=0"
 *
 * It refuses, with the reason on screen and in the log, when the switch is off, the build has no engine, the game is
 * not installed, or no Steamworks shim has been installed for it (the game cannot start without Steam, and Direct
 * never stands in for it; `--ez direct_allow_no_steam true` starts anyway, to look at the game's own Steam error
 * dialog during bring-up).
 */
class DirectLaunchActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply { gravity = Gravity.CENTER; setPadding(48, 48, 48, 48) }
        setContentView(status)
        val appId = intent.getStringExtra(DirectEngine.EXTRA_APP_ID) ?: DirectEngine.STS2
        if (!DirectEngine.present(this)) return refuse("This build of Lanner does not include the Direct engine.")
        if (!DirectEngine.on(this)) return refuse("The direct-engine experiment is off (Settings, Advanced, Experiments).")
        val plan = DirectEngine.plan(this, appId)
        if (plan is DirectEngine.Plan.Unavailable) return refuse(plan.reason)
        plan as DirectEngine.Plan.Ready
        if (plan.shim == null && !intent.getBooleanExtra(EXTRA_ALLOW_NO_STEAM, false)) {
            return refuse("No Steamworks shim at ${File(plan.paths.native, DirectEngine.STEAM_SHIM)}. The game needs Steam to start.")
        }
        status.text = "Lanner Direct: preparing ${plan.game.installDir.name}"
        Thread({ prepare(plan) }, "direct-prepare").start()
    }

    private fun refuse(reason: String) {
        Log.w(TAG, "not started: $reason")
        status.text = "Lanner Direct did not start.\n\n$reason"
    }

    private fun prepare(plan: DirectEngine.Plan.Ready) {
        try {
            val started = System.nanoTime()
            unpackKit(plan.paths.kit)
            for (dir in listOf(plan.paths.logs, plan.paths.cache)) dir.mkdirs()
            val natives = plan.paths.native.listFiles { f -> f.isFile && f.name.endsWith(".so") }.orEmpty().map { it to it.name }
            // The Linux Steamworks.NET the APK carries goes in first (replacing any file there), checked against the build's sha256.
            val pinned = DirectManaged.Pinned(BuildConfig.DIRECT_STEAMWORKS_NET_RELEASE, BuildConfig.DIRECT_STEAMWORKS_NET_SHA256)
            DirectManaged.install({ assets.open(it) }, plan.paths.managed, pinned)
            val managed = plan.paths.managed.listFiles { f -> f.isFile && f.name.endsWith(".dll") }.orEmpty().map { it to it.name }
            val extraEnv = DirectEngine.parseEnv(intent.getStringExtra(DirectEngine.EXTRA_ENV))
            // Images are linked in only when an AOT mode was asked for (unset = JIT only); a bad mode or full AOT without images is refused.
            val aotMode = DirectEngine.aotMode(extraEnv)
            // A typo in the save guard's switches is refused here, before anything starts (it must not silently run unguarded).
            DirectSaveGuard.mode(extraEnv[DirectSaveGuard.ENV_MODE]); DirectSaveGuard.max(extraEnv[DirectSaveGuard.ENV_MAX])
            val proxyAuto = DirectSteamProxy.enabled(extraEnv[DirectSteamProxy.ENV_MODE])
            if (proxyAuto) DirectSteamProxy.waitMs(extraEnv[DirectSteamProxy.ENV_WAIT_MS])
            // The user folder is the game's own unless direct_env points it at a copy; the guard in abort mode needs it to exist.
            val userDir = DirectEngine.effectiveUserDir(plan, extraEnv)
            if (userDir == plan.userDir) userDir.mkdirs()
            DirectEngine.saveGuardProblem(plan, extraEnv)?.let { throw IllegalStateException(it) }
            val aot = DirectEngine.aotImages(aotMode, plan.paths.aot)
            // The input buffer (docs/direct/input-3.md): its assembly is a startup hook only when the switch is on.
            val inputBuffer = DirectInputFeel.on(com.droiddeck.launcher.session.Experiments.on(this, com.droiddeck.launcher.session.Experiments.INPUT_BUFFER), extraEnv)
            val report = DirectCompose.compose(plan.game.installDir, plan.paths.kit, plan.paths.dotnet,
                aot = aot, natives = natives, managed = managed, properties = DirectEngine.preInitProperties(extraEnv),
                hooks = DirectInputFeel.hooks(inputBuffer))
            if (inputBuffer) {
                val hooks = File(plan.paths.dotnet, "direct.properties").readLines().firstOrNull { it.startsWith("STARTUP_HOOKS=") }.orEmpty()
                if (DirectInputFeel.ASSEMBLY in hooks) Log.i(TAG, "input buffer on: $hooks")
                else Log.w(TAG, "input buffer asked for but this build's kit has no ${DirectInputFeel.ASSEMBLY}.dll; the game runs without it")
            }
            DirectManaged.verify(plan.paths.managed, File(plan.paths.dotnet, DirectManaged.ASSEMBLY), pinned)
                ?.let { throw IllegalStateException(it) }
            val binds = DirectCompose.steamBinding(File(plan.paths.dotnet, "Steamworks.NET.dll"))
            // With no Steam library at all (direct_allow_no_steam, to see the game's own Steam error dialog) there is nothing to pair.
            if (binds != null && natives.isNotEmpty() && natives.none { it.second == "lib$binds.so" }) {
                throw IllegalStateException("The game's Steamworks.NET.dll binds $binds but ${plan.paths.native} has no lib$binds.so " +
                    "(${natives.joinToString { it.second }.ifEmpty { "no libraries" }}). The shim's name must follow the assembly; " +
                    "Direct composes with the Linux Steamworks.NET (binds steam_api), so the shim is installed as libsteam_api.so (docs/direct/steam-2.md).")
            }
            Log.i(TAG, "launch folder: ${report.line()} in ${(System.nanoTime() - started) / 1_000_000} ms")
            val extraArgs = intent.getStringExtra(DirectEngine.EXTRA_ARGS).orEmpty().split(' ').filter { it.isNotBlank() }
            val log = File(plan.paths.logs, "godot.log")
            val args = DirectEngine.commandLine(plan, listOf("--log-file", log.absolutePath) + extraArgs)
            // One place decides the frame target (docs/direct/pacing-1.md): the power state, or a switch; the engine, the display and
            // the thermal governor follow it. A typo in a pacing switch is refused here, before anything starts.
            val pacing = DirectPacing.launch(extraEnv, pluggedNow(), plan.paths.logs,
                java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date()))
            Log.i(TAG, "pacing: ${DirectPacing.line("at launch", pacing.target, pacing.target, null, pluggedNow())}; profile ${pacing.setting.profile.name.lowercase()}")
            val textures = DirectTex.choose(plan.game.pack, plan.paths.tex, extraEnv)
            Log.i(TAG, textures.line)
            // Order: the texture overlay (the user's direct_env wins over it), then the user's, then the pacing launch (it resolved the user's pacing switches itself).
            val env = DirectEngine.environment(plan, textures.env + extraEnv + pacing.env + DirectInputFeel.environment(inputBuffer))
            val library = plan.game.installDir.parentFile?.parentFile?.parentFile  // <library>/steamapps/common/<installdir>
            val mods = DirectMods.find(plan.game.installDir, userDir, library, plan.game.appId)
            if (mods.isNotEmpty()) {
                // #23: presence only, nothing is read or copied.
                Log.w(TAG, "mods found (${mods.joinToString { it.path }}); ${DirectMods.WARNING} ${DirectMods.ISSUE}")
                runOnUiThread { Toast.makeText(this, DirectMods.WARNING, Toast.LENGTH_LONG).show() }
            }
            Log.i(TAG, "engine arguments: ${args.size}; environment: ${env.keys.joinToString(" ")}; user folder $userDir")
            val engine = Intent().setComponent(ComponentName(packageName, DirectEngine.ACTIVITY))
                .putExtra(EXTRA_COMMAND_LINE_PARAMS, args.toTypedArray())
                .putExtra(EXTRA_ENVIRONMENT, env.map { "${it.key}=${it.value}" }.toTypedArray())
                .putExtra(EXTRA_DOTNET_DIR, plan.paths.dotnet.absolutePath)
                .putExtra(DirectEngine.EXTRA_APP_ID, plan.game.appId)
                .putExtra(EXTRA_ON_SCREEN_PAD, intent.getBooleanExtra(EXTRA_ON_SCREEN_PAD, true))
            if (proxyAuto) {
                // Off the lab's hands: the proxy is started here (the container session is in this process) and stopped when the engine's process is gone.
                when (val o = DirectSteamProxy.start(this, plan.game.appId, extraEnv)) {
                    is DirectSteamProxy.Outcome.Failed -> throw IllegalStateException("Steam proxy not started: ${o.reason}")
                    is DirectSteamProxy.Outcome.Started -> Log.i(TAG, "steam proxy started: ${o.line}")
                }
                watchEngineAndStopProxy(extraEnv)
            }
            runOnUiThread { startActivity(engine); finish() }
        } catch (e: Exception) {
            Log.e(TAG, "could not prepare the launch", e)
            runOnUiThread { refuse(e.message ?: e.toString()) }
        }
    }

    /** Whether a charger is attached now (the sticky battery broadcast), the input to the Performance / Battery choice. */
    private fun pluggedNow(): Boolean = DirectPacing.plugged(
        registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) ?: 0)

    /** Waits for the `:direct` process to appear and then to end, and stops the proxy. The proxy stops by itself when the game quits; this covers a cancel or a crash before the game connected. */
    private fun watchEngineAndStopProxy(env: Map<String, String>) {
        val context = applicationContext
        Thread({
            val manager = context.getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            val name = "$packageName:direct"
            fun alive() = manager.runningAppProcesses.orEmpty().any { it.processName == name }
            var waited = 0
            while (!alive() && waited < 60_000) { Thread.sleep(500); waited += 500 }
            while (alive()) Thread.sleep(2_000)
            DirectSteamProxy.stop(context, env)
        }, "direct-proxy-watch").apply { isDaemon = true; start() }
    }

    /** The kit travels in the APK as one stored zip; it is unpacked once per installed build. */
    private fun unpackKit(kit: File) {
        val stamp = File(kit, ".unpacked")
        val mark = packageManager.getPackageInfo(packageName, 0).lastUpdateTime.toString()
        if (stamp.isFile && stamp.readText() == mark) return
        kit.deleteRecursively()
        if (!kit.mkdirs()) throw IllegalStateException("cannot create $kit")
        var count = 0
        ZipInputStream(assets.open(KIT_ASSET).buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = File(entry.name).name
                if (entry.isDirectory || name.isEmpty()) continue
                File(kit, name).outputStream().use { zip.copyTo(it) }
                count++
            }
        }
        stamp.writeText(mark)
        Log.i(TAG, "kit unpacked: $count files")
    }

    companion object {
        private const val TAG = "DirectLaunch"
        const val KIT_ASSET = "direct/kit.zip"
        const val EXTRA_ALLOW_NO_STEAM = "direct_allow_no_steam"
        /** GodotActivity.EXTRA_COMMAND_LINE_PARAMS; spelled out so this file needs no engine classes. */
        const val EXTRA_COMMAND_LINE_PARAMS = "command_line_params"
        const val EXTRA_ENVIRONMENT = "direct_environment"
        const val EXTRA_DOTNET_DIR = "direct_dotnet_dir"
        const val EXTRA_ON_SCREEN_PAD = "direct_on_screen_pad"
    }
}
