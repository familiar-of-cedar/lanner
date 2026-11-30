package com.droiddeck.launcher.direct

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.Experiments
import com.droiddeck.launcher.session.SteamLibraries
import java.io.File

/**
 * Lanner Direct (experiment [Experiments.DIRECT_ENGINE], off by default): a Godot C# game runs as an Android process of
 * this app, on Lanner's Android build of the engine (tools/direct/engine), drawing to its own SurfaceView through the
 * phone's Vulkan driver. No container, no Xwayland, no gamescope, no bridge socket for the game.
 *
 * This file is in every build and has no engine code in it: it works out where things are and whether Direct can
 * start. The activity that hosts the engine (src/direct, [ACTIVITY]) is only compiled into builds that were given the
 * engine library (`-PdirectEngineAar=...`, see docs/direct/engine-1.md); [present] says whether this build has it.
 *
 * Where the game's files are, seen from Android (same uid, plain files, no proot):
 *
 * | Guest path (inside the container)                                  | Android path                                    |
 * |---|---|
 * | `/root/.local/share/Steam/steamapps/common/<installdir>/<Game>.pck` | `<files>/linuxfs/root/.local/share/Steam/...`   |
 * | the assemblies in `.../<installdir>/data_<asm>_windows_x86_64` | the same folder                                 |
 * | `/mnt/droiddeck-lib/<id>/steamapps/common/...` (added libraries)    | the library's own host path ([SteamLibraries])  |
 * | `/root/.local/share/SlayTheSpire2/` (the container engine's user://) | `<files>/linuxfs/root/.local/share/SlayTheSpire2` |
 *
 * `<files>` is `Context.getFilesDir()`. Direct's own files live in `<files>/direct/`: `kit/` (runtime and framework,
 * unpacked from the APK), `launch/<appid>/dotnet/` (what the runtime loads, rebuilt when an input changes),
 * `aot/<appid>/` (ahead-of-time images, squad D2), `native/<appid>/` (the Steam shim, squad D3, as libsteam_api.so with the
 * Linux Steamworks.NET below, or libsteam_api64.so for the depot's own Windows one), `managed/<appid>/` (assemblies that replace the
 * game's own of that name: D3's Linux Steamworks.NET.dll), `logs/`.
 */
object DirectEngine {
    const val ACTIVITY = "com.droiddeck.launcher.direct.DirectEngineActivity"
    const val EXTRA_APP_ID = "direct_app_id"
    /** Extra engine arguments, appended after ours (for the lab: `--es direct_args "--max-fps 60"`). */
    const val EXTRA_ARGS = "direct_args"
    /** Extra environment for this launch, `K=V` separated by newlines or `;` (DROIDDECK_NATIVE_*, DROIDDECK_DIRECT_*). */
    const val EXTRA_ENV = "direct_env"
    const val STS2 = "2868840"
    const val GUEST_HOME = "root"
    /**
     * The shim's file name follows the Steamworks.NET.dll the launch folder ends up with: `libsteam_api.so` for the Linux
     * build (callback structs packed to 4 bytes, the same as Valve's Linux library and the shim; `managed/<appid>/` carries it),
     * `libsteam_api64.so` for the Windows depot's own copy (packed to 8: callbacks with 64-bit members are misread, so that
     * pairing is only for a first look at the Steam dialog; docs/direct/steam-2.md).
     */
    val STEAM_SHIMS = listOf("libsteam_api.so", "libsteam_api64.so")
    const val STEAM_SHIM = "libsteam_api.so"

    class Game(val appId: String, val installDir: File, val pack: File, val assembly: String, val data: File)

    class Paths(val files: File, val appId: String) {
        val rootfs = File(files, LinuxRuntime.DIR)
        val work = File(files, "direct")
        val kit = File(work, "kit")
        val dotnet = File(work, "launch/$appId/dotnet")
        val aot = File(work, "aot/$appId")
        val native = File(work, "native/$appId")
        val managed = File(work, "managed/$appId")
        val logs = File(work, "logs")
        val cache = File(work, "cache/$appId")
        val tex = File(work, "tex/$appId")
        val guestHome = File(rootfs, GUEST_HOME)
        val primaryLibrary = File(guestHome, ".local/share/Steam")
    }

    sealed class Plan {
        class Ready(val game: Game, val paths: Paths, val userDir: File, val shim: File?) : Plan()
        class Unavailable(val reason: String) : Plan()
    }

    /** This build carries the engine library and the host activity. */
    fun present(context: Context): Boolean = context.resources.getBoolean(R.bool.direct_engine_present)

    fun on(context: Context): Boolean = Experiments.on(context, Experiments.DIRECT_ENGINE)

    /** `"installdir" "<name>"` from Steam's appmanifest; the folder under steamapps/common. */
    internal fun installDir(manifest: String): String? =
        Regex("\"installdir\"\\s+\"([^\"]+)\"").find(manifest)?.groupValues?.get(1)

    /** The game in one Steam library folder, or null. Needs the pack and one managed data folder beside it. */
    internal fun findGame(library: File, appId: String): Game? {
        val manifest = File(library, "steamapps/appmanifest_$appId.acf").takeIf { it.isFile } ?: return null
        val name = installDir(runCatching { manifest.readText() }.getOrDefault("")) ?: return null
        val dir = File(library, "steamapps/common/$name")
        val pack = dir.listFiles { f -> f.isFile && f.name.endsWith(".pck", ignoreCase = true) }.orEmpty()
            .maxByOrNull { it.length() } ?: return null
        val (assembly, data) = DirectCompose.dataDir(dir) ?: return null
        return Game(appId, dir, pack, assembly, data)
    }

    /**
     * user:// for a game: the folder the container engine already uses, so saves, settings and the pipeline cache are
     * the same files on both paths. Godot on Linux puts a project with a custom user folder at
     * `$XDG_DATA_HOME/<custom_user_dir_name>`; Slay the Spire 2's is `SlayTheSpire2` (docs/research/mali-10a-native-1.md).
     */
    internal fun userDir(paths: Paths, appId: String): File? = when (appId) {
        STS2 -> File(paths.guestHome, ".local/share/SlayTheSpire2")
        else -> null
    }

    fun plan(context: Context, appId: String, libraries: List<File>? = null): Plan {
        val paths = Paths(context.filesDir, appId)
        val user = userDir(paths, appId) ?: return Plan.Unavailable("Direct has no user folder mapping for app $appId")
        val all = libraries ?: (listOf(paths.primaryLibrary) + runCatching { SteamLibraries.list(context).map { it.host } }.getOrDefault(emptyList()))
        val game = all.firstNotNullOfOrNull { findGame(it, appId) }
            ?: return Plan.Unavailable("app $appId is not installed in ${all.joinToString { it.path }}")
        val shim = STEAM_SHIMS.map { File(paths.native, it) }.firstOrNull { it.isFile }
        return Plan.Ready(game, paths, user, shim)
    }

    /**
     * The engine's command line. `--main-pack` is an absolute path: the engine reads it with plain system calls
     * (DROIDDECK_DIRECT=1, tools/direct/engine/patches/android_direct_files.py).
     */
    fun commandLine(plan: Plan.Ready, extra: List<String> = emptyList()): List<String> =
        listOf("--main-pack", plan.game.pack.absolutePath, "--rendering-driver", "vulkan", "--print-fps") + extra

    /** The user folder the engine will use: `DROIDDECK_DIRECT_USER_DIR` from the launch environment (a copy of the saves for a lab run) or the plan's own. */
    fun effectiveUserDir(plan: Plan.Ready, extra: Map<String, String>): File =
        extra[ENV_USER_DIR]?.takeIf { it.isNotBlank() }?.let { File(it) } ?: plan.userDir

    /**
     * Abort mode must not start without something to watch: the guard (DirectEngineActivity) silently has nothing to do when
     * the user folder does not exist, which with `DROIDDECK_DIRECT_USER_DIR=<copy>` mistyped would run unguarded. Returns the
     * reason to refuse the launch, or null.
     */
    fun saveGuardProblem(plan: Plan.Ready, extra: Map<String, String>): String? {
        if (DirectSaveGuard.mode(extra[DirectSaveGuard.ENV_MODE]) != DirectSaveGuard.Mode.ABORT) return null
        val dir = effectiveUserDir(plan, extra)
        if (dir.isDirectory) return null
        return "${DirectSaveGuard.ENV_MODE}=abort but the user folder $dir does not exist, so nothing could be watched " +
            "(${if (extra[ENV_USER_DIR].isNullOrBlank()) "the game has no saves yet" else "$ENV_USER_DIR points at a missing copy"})"
    }

    /**
     * Process environment the engine reads at start; set before the engine library is initialised. [extra] (`direct_env`) wins over every
     * default. When a Steam shim is installed the Steam settings get defaults too: the socket the container's proxy listens on
     * (`lanner-steam-run --socket /tmp/lst.sock`, seen from Android under the rootfs) and the path prefix that turns Steam's container paths into
     * Android ones. Both come from the app's real files folder, not a hard-coded user.
     */
    fun environment(plan: Plan.Ready, extra: Map<String, String> = emptyMap()): Map<String, String> = (linkedMapOf(
        "DROIDDECK_DIRECT" to "1",
        "DROIDDECK_DIRECT_DOTNET_DIR" to plan.paths.dotnet.absolutePath,
        ENV_USER_DIR to plan.userDir.absolutePath,
        "DROIDDECK_DIRECT_CACHE_DIR" to plan.paths.cache.absolutePath,
        // The same choices the container engine runs with: the game is 2D, Forward+ only costs start-up time.
        "DROIDDECK_NATIVE_RENDERING_METHOD" to "mobile",
        "DROIDDECK_NATIVE_LOG_TIME" to "1",
        // Shader and pipeline caches of this engine stay out of the save folder it shares with the container engine.
        ENV_RENDER_CACHE_DIR to File(plan.paths.cache, "render").absolutePath,
        // Diagnostics that cost nothing while frames are drawn (direct_diag.h); "0" in direct_env turns either off.
        ENV_TIMELINE to "1",
        ENV_STALL_DUMP to "10",
        ENV_STALL_FILE to File(plan.paths.logs, "stall.txt").absolutePath,
        // Pad presses reach the frame that read them (input_same_frame.py; ignored by an engine without that patch).
        "DROIDDECK_NATIVE_INPUT_FLUSH" to "process",
        "SteamAppId" to plan.game.appId,
        "SteamGameId" to plan.game.appId,
    ) + steamDefaults(plan) + extra).let(::withCensus)

    const val ENV_USER_DIR = "DROIDDECK_DIRECT_USER_DIR"
    const val ENV_RENDER_CACHE_DIR = "DROIDDECK_DIRECT_RENDER_CACHE_DIR"
    const val ENV_TIMELINE = "DROIDDECK_DIRECT_TIMELINE"
    const val ENV_STALL_DUMP = "DROIDDECK_DIRECT_STALL_DUMP"
    const val ENV_STALL_FILE = "DROIDDECK_DIRECT_STALL_FILE"
    const val ENV_STEAM_SOCKET = "LANNER_STEAM_SOCKET"
    const val ENV_STEAM_ROOT_PREFIX = "LANNER_STEAM_ROOT_PREFIX"
    /** The socket as the container's launcher names it (`lanner-steam-run --socket`). */
    const val GUEST_STEAM_SOCKET = "/tmp/lst.sock"

    /** Where the proxy's socket is, seen from Android. */
    fun steamSocket(paths: Paths): File = File(paths.rootfs, GUEST_STEAM_SOCKET.removePrefix("/"))

    internal fun steamDefaults(plan: Plan.Ready): Map<String, String> =
        if (plan.shim == null) emptyMap()
        else linkedMapOf(ENV_STEAM_SOCKET to steamSocket(plan.paths).absolutePath, ENV_STEAM_ROOT_PREFIX to plan.paths.rootfs.absolutePath)

    internal fun parseEnv(text: String?): Map<String, String> = text.orEmpty().split('\n', ';').mapNotNull { line ->
        val eq = line.indexOf('=')
        if (eq <= 0) null else line.substring(0, eq).trim() to line.substring(eq + 1).trim()
    }.toMap()

    /**
     * `DROIDDECK_DIRECT_PAD_DEVICE=0..15`: the joypad number Lanner's pad takes in the engine (default 15, clear of the real
     * controllers Godot numbers from 0). The game's own-input strategy picks its glyph set from the name of joypad 0 only
     * (docs/direct/input-2.md), so 0 is the lab's way to see the Xbox 360 glyphs; a real controller would then share the number.
     */
    const val ENV_PAD_DEVICE = "DROIDDECK_DIRECT_PAD_DEVICE"
    const val DEFAULT_PAD_DEVICE = 15
    fun padDevice(raw: String?): Int = raw?.trim()?.toIntOrNull()?.takeIf { it in 0..15 } ?: DEFAULT_PAD_DEVICE

    /**
     * The shim's two pad switches (tools/direct/steam/src/shim_core.cpp, docs/direct/input-2.md). The host sets neither: the
     * shim's defaults apply (`LANNER_STEAM_OVERLAY_NOTICES=drop`, `LANNER_STEAM_INPUT=steam`) and `direct_env` overrides them
     * for a launch, which is how the lab A/Bs them. Named here so the tests pin the spelling the docs give the lab.
     */
    const val ENV_STEAM_OVERLAY_NOTICES = "LANNER_STEAM_OVERLAY_NOTICES"
    const val ENV_STEAM_INPUT = "LANNER_STEAM_INPUT"

    const val ENV_MONO_AOT_MODE = "DROIDDECK_DIRECT_MONO_AOT_MODE"

    const val ENV_PREINIT = "DROIDDECK_DIRECT_PREINIT"
    const val ENV_MONO_OPTIONS = "DROIDDECK_DIRECT_MONO_OPTIONS"
    /** Debug switch: Mono's AOT census log (`AOT: FOUND method` / `AOT NOT FOUND`) on, which the runtime writes to logcat. */
    const val ENV_MONO_CENSUS = "DROIDDECK_DIRECT_MONO_CENSUS"

    /** The Mono AOT mode asked for (MonoAotMode number): null = JIT only, no images; 1 = images with JIT fallback; 3 = full AOT. */
    class AotMode(val mode: Int?)

    /**
     * `DROIDDECK_DIRECT_MONO_AOT_MODE`: unset or empty = JIT only (the images are not even linked into the launch folder),
     * `1` = normal AOT (an image where there is one, JIT for the rest), `3` = full AOT (no JIT; needs full images, and the
     * engine calls mono_jit_set_aot_mode(3) before the runtime's first call, tools/direct/engine/patches/direct_dotnet_dir.py).
     * Anything else is refused: hybrid (2) crashed in squad D2b's probe, 5/8 (interpreter) do not compile for this game.
     */
    fun aotMode(env: Map<String, String>): AotMode {
        val raw = env[ENV_MONO_AOT_MODE]?.trim().orEmpty()
        if (raw.isEmpty() || raw == "0") return AotMode(null)
        val n = raw.toIntOrNull()
        if (n == 1 || n == 3) return AotMode(n)
        throw IllegalArgumentException("$ENV_MONO_AOT_MODE=$raw is not supported: use 1 (normal AOT) or 3 (full AOT), or leave it unset for JIT only (hybrid crashes, docs/direct/aot-2.md)")
    }

    /**
     * `DROIDDECK_DIRECT_PREINIT` (docs/direct/mono-init-1.md): the pre-init assembly from the kit runs as a .NET startup hook
     * unless this is `0`/`off`, which composes the launch folder with an empty `STARTUP_HOOKS`, so the assembly is not even
     * loaded (the lab's way to see the unfixed start-up). Other values (`dry`, `force`) are read by the assembly itself.
     * Returns the runtime properties to hand to [DirectCompose.compose].
     */
    fun preInitProperties(env: Map<String, String>): Map<String, String> =
        when (env[ENV_PREINIT]?.trim()?.lowercase()) {
            "0", "off" -> mapOf("STARTUP_HOOKS" to "")
            else -> emptyMap()
        }

    /** The folder of `<Assembly>.dll.so` images to link into the launch folder for [mode], or null (JIT only). Full AOT without images is refused: it cannot run. */
    fun aotImages(mode: AotMode, aotDir: File): File? {
        val m = mode.mode ?: return null
        val has = aotDir.listFiles { f -> f.isFile && f.name.endsWith(".dll.so") }.orEmpty().isNotEmpty()
        if (!has && m == 3) throw IllegalStateException("Full AOT (mode 3) needs the images in $aotDir; there are none (JIT is off in that mode)")
        return aotDir.takeIf { has }
    }

    /** The census switch expands to Mono's logger variables (read from the environment by the runtime itself, which logs to logcat on Android). */
    internal fun withCensus(env: Map<String, String>): Map<String, String> =
        if (env[ENV_MONO_CENSUS]?.let { it == "1" || it == "true" } == true)
            env + mapOf("MONO_LOG_LEVEL" to "debug", "MONO_LOG_MASK" to "aot") else env

    /** The intent that starts the host activity, or null when this build has no engine or the switch is off. */
    fun launchIntent(context: Context, appId: String): Intent? {
        if (!present(context) || !on(context)) return null
        return Intent().setComponent(ComponentName(context.packageName, ACTIVITY)).putExtra(EXTRA_APP_ID, appId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
