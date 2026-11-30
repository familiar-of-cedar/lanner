package com.droiddeck.launcher.settings

import android.content.Context
import android.content.pm.ActivityInfo
import com.droiddeck.launcher.agent.AgentAccess
import com.droiddeck.launcher.agent.AgentRemote
import com.droiddeck.launcher.agent.LabAgentControl
import com.droiddeck.launcher.agent.RemotePairing
import com.droiddeck.launcher.agent.RemotePip
import com.droiddeck.launcher.core.AppLanguage
import com.droiddeck.launcher.core.AppUiPrefs
import com.droiddeck.launcher.core.BackgroundAppLimit
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.session.EnhancedDiagnostics
import com.droiddeck.launcher.session.Experiments
import com.droiddeck.launcher.session.OfflineMode
import com.droiddeck.launcher.session.SessionPrefs as P
import com.droiddeck.launcher.telemetry.TelemetryUploadSettings
import com.droiddeck.launcher.update.KadbInstaller

/**
 * Every setting of the app, described once. The settings screen, its search, the deep links
 * (lanner://settings/<id>) and the remote methods settings.list / settings.get / settings.set are generated from [all].
 */
object SettingsRegistry {
    const val REMOTE_CONTROL = "diag.remote_control"
    const val REMOTE_PAIRING = "diag.remote_pairing"
    const val DEBUGGING_TOOLS = "diag.debugging_tools"
    const val KADB_INSTALL = "diag.kadb_install"

    /**
     * The settings a remote command can never change, enforced again in [RemoteSettings]: the remote-control switch and
     * its pairing, and the two switches that widen what a remote command can reach (the shell behind Debugging tools,
     * and installs with no prompt). Only a hand on the phone changes them.
     */
    val PHONE_ONLY_IDS = setOf(REMOTE_CONTROL, REMOTE_PAIRING, DEBUGGING_TOOLS, KADB_INSTALL)

    val sections = listOf(
        Section("look", "Look and feel"),
        Section("games", "Games and library"),
        Section("display", "Display and screens"),
        Section("controls", "Controls"),
        Section("sound", "Sound"),
        Section("performance", "Performance and memory"),
        Section("downloads", "Downloads"),
        Section("diagnostics", "Logs and remote control"),
        Section("experiments", "Experiments", folded = true),
    )

    private val KILL_SWITCH = "This is the owner's kill switch for Claude: it can only be changed on the phone itself."
    private val WIDENS_REMOTE = "This widens what remote commands can reach, so it can only be changed on the phone itself."

    private fun yn(v: Boolean) = if (v) "on" else "off"

    private fun bool(
        id: String, title: String, section: String, description: String, default: Boolean,
        get: (Context) -> Boolean, set: (Context, Boolean) -> Unit,
        synonyms: List<String> = emptyList(), advanced: Boolean = false, applies: Applies = Applies.NOW,
        note: String? = null, rebuildsUi: Boolean = false,
    ) = Setting(id, title, section, description, SettingType.BOOL, default, get, { c, v -> set(c, v as Boolean); null },
        synonyms = synonyms, advanced = advanced, applies = applies, note = note, rebuildsUi = rebuildsUi)

    /** A choice stored as text. */
    private fun choice(
        id: String, title: String, section: String, description: String, default: String, options: List<Option>,
        get: (Context) -> String, set: (Context, String) -> Unit,
        synonyms: List<String> = emptyList(), advanced: Boolean = false, applies: Applies = Applies.NOW,
        note: String? = null, rebuildsUi: Boolean = false,
    ) = Setting(id, title, section, description, SettingType.CHOICE, default, get, { c, v -> set(c, v as String); null },
        options = options, synonyms = synonyms, advanced = advanced, applies = applies, note = note, rebuildsUi = rebuildsUi)

    /** A choice stored as a whole number; the value is passed as text. */
    private fun intChoice(
        id: String, title: String, section: String, description: String, default: Int, options: List<Pair<Int, String>>,
        get: (Context) -> Int, set: (Context, Int) -> Unit,
        synonyms: List<String> = emptyList(), advanced: Boolean = false, applies: Applies = Applies.NOW,
        note: String? = null, rebuildsUi: Boolean = false,
    ) = Setting(id, title, section, description, SettingType.CHOICE, default.toString(), { c -> get(c).toString() },
        { c, v -> set(c, (v as String).toInt()); null },
        options = options.map { Option(it.first.toString(), it.second) }, synonyms = synonyms, advanced = advanced,
        applies = applies, note = note, rebuildsUi = rebuildsUi)

    private fun int(
        id: String, title: String, section: String, description: String, default: Int, min: Int, max: Int,
        get: (Context) -> Int, set: (Context, Int) -> Unit,
        synonyms: List<String> = emptyList(), advanced: Boolean = false, applies: Applies = Applies.NOW,
    ) = Setting(id, title, section, description, SettingType.INT, default, get, { c, v -> set(c, v as Int); null },
        min = min, max = max, synonyms = synonyms, advanced = advanced, applies = applies)

    private fun text(
        id: String, title: String, section: String, description: String, default: String,
        get: (Context) -> String, set: (Context, String) -> String?,
        synonyms: List<String> = emptyList(), advanced: Boolean = false, secret: Boolean = false, note: String? = null,
    ) = Setting(id, title, section, description, SettingType.TEXT, default, get, { c, v -> set(c, v as String) },
        synonyms = synonyms, advanced = advanced, secret = secret, note = note)

    private val orientations = listOf(
        ActivityInfo.SCREEN_ORIENTATION_USER to "Follow the phone",
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to "Portrait",
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE to "Landscape, either way up",
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to "Landscape",
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE to "Landscape, upside down",
    )

    private val autoOnOff = listOf(Option("auto", "Automatic"), Option("on", "On"), Option("off", "Off"))

    private val themes = listOf("lanner" to "Lanner", "graphite" to "Graphite", "paper" to "Paper", "blue" to "Icon blue",
        "electric" to "Electric", "inner_gamer" to "Inner gamer", "gradient" to "Gradient")

    private val languages: List<Option> = listOf(Option(AppLanguage.SYSTEM, "Phone's language")) +
        AppLanguage.supported.map { Option(it, java.util.Locale.forLanguageTag(it).getDisplayName(java.util.Locale.ENGLISH)) }

    private fun experiments(): List<Setting> {
        val toggles = Experiments.toggles.map { sw ->
            Setting("exp.${sw.id}", "Experiment: ${sw.id}", "experiments", "A performance experiment (${sw.id}); changes take effect with the next game session.",
                SettingType.BOOL, false, { c -> sw.id in Experiments.enabled(c) }, { c, v -> Experiments.setOne(c, sw.id, v as Boolean); null },
                advanced = true, applies = Applies.NEXT_SESSION, titleRes = sw.label, synonyms = listOf("experiment", "perf", "test"))
        }
        fun group(id: String, title: String, items: List<Experiments.Switch>) = Setting(id, title, "experiments",
            "One of: ${items.joinToString(", ") { it.id }}.", SettingType.CHOICE, "none",
            { c -> Experiments.enabled(c).let { on -> items.firstOrNull { it.id in on }?.id ?: "none" } },
            { c, v ->
                val on = Experiments.enabled(c)
                val cleared = on - items.map { it.id }.toSet()
                Experiments.set(c, if (v == "none") cleared else Experiments.with(cleared, v as String, true)); null
            },
            options = listOf(Option("none", "Off")) + items.map { Option(it.id, it.id) }, advanced = true, applies = Applies.NEXT_SESSION,
            synonyms = listOf("experiment"))
        return toggles + group("exp.present", "Experiment: frame presentation", Experiments.present) +
            group("exp.fex_order", "Experiment: FEX memory order", Experiments.fexOrder)
    }

    val all: List<Setting> by lazy {
        listOf(
            // ---- Look and feel
            choice("look.theme", "Theme", "look", "Colours of the Lanner screens.", "lanner", themes.map { Option(it.first, it.second) },
                P::theme, P::setTheme, synonyms = listOf("colour", "color", "dark", "light", "skin"), rebuildsUi = true),
            intChoice("look.scale", "Interface size", "look", "Scales text and buttons on the Lanner screens.", AppUiPrefs.DEFAULT_SCALE,
                AppUiPrefs.scales.map { it to "$it %" }, AppUiPrefs::scale, AppUiPrefs::setScale,
                synonyms = listOf("zoom", "text size", "font", "bigger", "smaller"), rebuildsUi = true),
            choice("look.language", "Language", "look", "Language of Lanner. Changing it rebuilds the screen.", AppLanguage.SYSTEM, languages,
                AppLanguage::chosen, AppLanguage::setChosen, synonyms = listOf("locale", "translation"), rebuildsUi = true),
            bool("look.rail_labels", "Show labels on the side menu", "look", "Names under the side menu icons.", false,
                P::railLabels, P::setRailLabels, synonyms = listOf("sidebar", "rail", "icons"), rebuildsUi = true),
            bool("look.low_storage_warning", "Warn when storage is low", "look", "Shows a notice when the phone is nearly full.", true,
                P::lowStorageWarning, P::setLowStorageWarning, synonyms = listOf("space", "disk")),
            bool("look.fullscreen", "Hide the status bar in Lanner", "look", "Full screen for the Lanner screens.", true,
                P::launcherFullscreen, P::setLauncherFullscreen, synonyms = listOf("immersive", "status bar", "navigation bar"), rebuildsUi = true),
            intChoice("look.orientation", "Lanner screen rotation", "look", "How the Lanner screens rotate.", ActivityInfo.SCREEN_ORIENTATION_USER,
                orientations, AppUiPrefs::orientation, AppUiPrefs::setOrientation, synonyms = listOf("landscape", "portrait", "rotate"), rebuildsUi = true),
            bool("look.build_watermark", "Show the build number on screen", "look", "A small build label in the corner, handy for screenshots.", false,
                { c -> P.buildWatermarkEnabled(c) }, { c, v -> P.setBuildWatermarkEnabled(c, v); com.droiddeck.launcher.ui.BuildWatermark.refresh(c) },
                synonyms = listOf("version", "label"), advanced = true),

            // ---- Games and library
            choice("games.startup", "On start-up", "games", "What Lanner does when it opens.", P.STARTUP_OFF,
                listOf(Option(P.STARTUP_OFF, "Show the library"), Option(P.STARTUP_STEAM, "Start Steam")),
                P::startupSession, P::setStartupSession, synonyms = listOf("autostart", "boot", "launch steam")),
            bool("games.return_after_game", "Return to Lanner after a game", "games", "Comes back to the library when a game quits.", true,
                P::returnAfterGame, P::setReturnAfterGame, synonyms = listOf("exit", "close")),
            bool("games.standby_after_game", "Standby after a game", "games", "Pauses Steam after a game quits.", false,
                { c -> P.standbyAfterGame(c) }, { c, v -> c.getSharedPreferences("session", Context.MODE_PRIVATE).edit().putBoolean("standbyAfterGame", v).apply() },
                synonyms = listOf("sleep", "idle"), advanced = true),
            bool("games.offline", "Steam offline mode", "games", "Starts Steam without signing in online. Needs a signed-in account.", false,
                OfflineMode::enabled, OfflineMode::setEnabled, synonyms = listOf("no internet", "login"), applies = Applies.NEXT_SESSION),
            bool("games.shader_precache", "Pre-build shaders", "games", "Downloads and prepares shaders before play to cut stutter.", false,
                { c -> P.shaderPrecache(c) }, P::setShaderPrecache, synonyms = listOf("stutter", "cache"), applies = Applies.NEXT_SESSION),
            bool("games.library_titles", "Show game titles", "games", "Titles under the library cards.", true,
                P::libraryShowTitle, P::setLibraryShowTitle, rebuildsUi = true),
            bool("games.library_sizes", "Show game sizes", "games", "Install size under the library cards.", true,
                P::libraryShowSize, P::setLibraryShowSize, rebuildsUi = true),
            intChoice("games.card_size", "Library card size", "games", "How large the library cards are.", 2,
                (0..4).map { it to "Level $it" }, P::libraryCardLevel, P::setLibraryCardLevel, rebuildsUi = true),
            bool("games.wifi_discovery", "Find devices on Wi-Fi", "games", "Lets Steam see other devices on the network (Android needs the Location permission).", false,
                P::wifiDiscoveryEnabled, P::setWifiDiscoveryEnabled, synonyms = listOf("lan", "network", "location"), applies = Applies.SYSTEM_DIALOG,
                note = "Android may ask for the Location permission on the phone"),

            // ---- Display and screens
            intChoice("display.session_orientation", "Game rotation", "display", "How the game screen rotates.", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                orientations, P::orientation, P::setOrientation, synonyms = listOf("landscape", "portrait", "rotate"), applies = Applies.NEXT_SESSION),
            choice("display.dual_screen", "Second screen for Lanner", "display", "Use a second screen (foldable cover, dock) for the library.", "auto", autoOnOff,
                P::dualScreenMode, P::setDualScreenMode, synonyms = listOf("fold", "external display", "dock")),
            choice("display.dual_screen_sessions", "Second screen for games", "display", "Use a second screen while a game runs.", "auto", autoOnOff,
                P::dualScreenSessionMode, P::setDualScreenSessionMode, synonyms = listOf("fold", "external display", "dock")),
            bool("display.dual_screen_controls", "Controls on the second screen", "display", "Touch controls on the second screen during games.", true,
                P::dualScreenSessionControls, P::setDualScreenSessionControls, rebuildsUi = true),
            bool("display.android_keyboard", "Use the Android keyboard for text", "display", "Typing in games uses the phone's own keyboard.", false,
                P::androidTextFieldKeyboard, P::setAndroidTextFieldKeyboard, synonyms = listOf("typing", "ime"), rebuildsUi = true),
            bool("display.hud", "Performance overlay", "display", "Shows the game overlay while playing.", false,
                P::hudEnabled, P::setHudEnabled, synonyms = listOf("hud", "fps counter", "mangohud", "stats")),
            bool("display.hud_fps", "Overlay: frame rate", "display", "Show the FPS in the overlay.", true, P::hudShowFps, P::setHudShowFps, advanced = true),
            bool("display.hud_battery", "Overlay: battery", "display", "Show the battery in the overlay.", true, P::hudShowBattery, P::setHudShowBattery, advanced = true),
            bool("display.hud_graph", "Overlay: frame-time graph", "display", "Show the graph in the overlay.", true, P::hudShowGraph, P::setHudShowGraph, advanced = true),
            choice("display.memory_hud", "Memory overlay", "display", "Shows memory use over the game.", P.MEMORY_HUD_OFF,
                listOf(Option(P.MEMORY_HUD_OFF, "Off"), Option(P.MEMORY_HUD_SIMPLE, "Simple"), Option(P.MEMORY_HUD_ADVANCED, "Detailed")),
                P::memoryHud, P::setMemoryHud, synonyms = listOf("ram", "hud")),
            bool("display.bottom_hud", "Stats on the bottom screen", "display", "Stats strip on the second screen.", true, P::bottomHud, P::setBottomHud, advanced = true),
            bool("display.bottom_strip_tabs", "Stats strip on every tab", "display", "Keeps the bottom stats strip on all tabs.", true,
                P::bottomStripOnTabs, P::setBottomStripOnTabs, advanced = true),

            // ---- Controls
            choice("controls.touch", "Touch input", "controls", "What touching the game screen does.", P.TOUCH_AUTO,
                listOf(Option(P.TOUCH_AUTO, "Automatic"), Option(P.TOUCH_PAD, "Touchpad"), Option(P.TOUCH_DIRECT, "Direct touch"),
                    Option(P.TOUCH_GESTURES, "Gestures"), Option(P.TOUCH_OFF, "Off")),
                P::touchMode, P::setTouchMode, synonyms = listOf("mouse", "trackpad", "touchscreen")),
            choice("controls.on_screen", "On-screen controls", "controls", "When the on-screen buttons show.", P.OSC_AUTO,
                listOf(Option(P.OSC_AUTO, "Automatic"), Option(P.OSC_ALWAYS, "Always"), Option(P.OSC_STEAM_QAM, "Steam quick menu"),
                    Option(P.OSC_STEAM_TOUCH, "Steam touch"), Option(P.OSC_NEVER, "Never")),
                P::oscMode, P::setOscMode, synonyms = listOf("osc", "buttons", "gamepad", "overlay")),
            choice("controls.controller", "Controller type", "controls", "The controller games see.", P.CONTROLLER_DECK,
                listOf(Option(P.CONTROLLER_DECK, "Steam Deck"), Option(P.CONTROLLER_XBOX360, "Xbox 360"), Option(P.CONTROLLER_STEAM, "Steam Controller"),
                    Option(P.CONTROLLER_DS4, "DualShock 4"), Option(P.CONTROLLER_DUALSENSE, "DualSense"), Option(P.CONTROLLER_NONE, "None")),
                P::steamController, P::setSteamController, synonyms = listOf("gamepad", "pad", "xbox", "playstation"), applies = Applies.NEXT_SESSION),
            bool("controls.low_latency", "Low-latency input", "controls", "Sends input with the least delay.", true,
                P::lowLatency, P::setLowLatency, synonyms = listOf("lag", "delay")),
            bool("controls.evdev_mouse", "Mouse through evdev", "controls", "Reads an attached mouse directly.", false,
                P::evdevMouse, P::setEvdevMouse, advanced = true, applies = Applies.NEXT_SESSION),
            bool("controls.direct_cursor", "Direct cursor", "controls", "Draws the cursor straight from touch.", false,
                P::directCursor, P::setDirectCursor, advanced = true),
            bool("controls.back_hold", "Hold Back to open the menu", "controls", "Holding the Back button opens the game menu.", true, P::backHold, P::setBackHold),
            bool("controls.back_inverted", "Swap Back actions", "controls", "Swaps what single and double Back do.", false,
                P::backActionsInverted, P::setBackActionsInverted, rebuildsUi = true),
            intChoice("controls.back_double_tap_ms", "Double-Back speed", "controls", "How quickly the second Back press must follow.", 500,
                P.BACK_DOUBLE_TAP_MS_OPTIONS.map { it to "$it ms" }, P::backDoubleTapMs, P::setBackDoubleTapMs, advanced = true),

            // ---- Sound
            bool("sound.game_sound", "Game sound", "sound", "Plays the game's audio.", false, P::gameSound, P::setGameSound, synonyms = listOf("audio", "mute", "volume")),
            bool("sound.direct_audio", "Direct audio path", "sound", "Low-latency audio output.", true, P::directAudio, P::setDirectAudio,
                synonyms = listOf("aaudio", "latency"), advanced = true, applies = Applies.NEXT_SESSION),
            bool("sound.mic", "Microphone for games", "sound", "Lets games hear the microphone (Android asks for the permission once).", false,
                P::micEnabled, P::setMicEnabled, synonyms = listOf("voice", "chat", "record"), applies = Applies.SYSTEM_DIALOG,
                note = "Android asks for the microphone permission on the phone the first time"),

            // ---- Performance and memory
            bool("perf.clear_cached_apps", "Clear background apps before a game", "performance", "Frees memory by closing cached apps (needs Wireless debugging paired).", false,
                P::clearCachedApps, P::setClearCachedApps, synonyms = listOf("ram", "kill apps", "memory"), applies = Applies.NEXT_SESSION),
            intChoice("perf.background_app_limit", "Background app limit", "performance", "How many apps Android keeps cached (needs Wireless debugging paired).", BackgroundAppLimit.OFF,
                listOf(BackgroundAppLimit.OFF to "Off", 4 to "4 apps", 1 to "1 app", 0 to "None"), P::backgroundAppLimit,
                { c, v -> P.setBackgroundAppLimit(c, v); if (v == BackgroundAppLimit.OFF) BackgroundAppLimit.restoreAsync(c) },
                synonyms = listOf("ram", "cached", "phantom"), applies = Applies.NEXT_SESSION),
            int("perf.ram_cap_mb", "Memory cap (MB)", "performance", "Limits memory use for the game; 0 means no cap.", 0, 0, 65536,
                P::ramCapMb, P::setRamCapMb, synonyms = listOf("ram", "limit"), advanced = true, applies = Applies.NEXT_SESSION),
            int("perf.vram_cap_mb", "Video memory cap (MB)", "performance", "Limits video memory; 0 means no cap.", 0, 0, 65536,
                P::vramCapMb, P::setVramCapMb, synonyms = listOf("vram", "gpu memory"), advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.zram_client", "Compress memory for the client", "performance", "Uses zram for the Steam client.", true, P::zramClient, P::setZramClient,
                advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.gpu_clock_pin", "Pin GPU clock", "performance", "Holds the GPU clock steady.", false, P::gpuClockPin, P::setGpuClockPin,
                synonyms = listOf("frequency", "boost"), advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.fast_sync", "Fast sync (ntsync)", "performance", "Faster thread synchronisation.", true, P::fastSync, P::setFastSync,
                synonyms = listOf("ntsync", "esync", "fsync"), advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.fsync_first", "Prefer fsync", "performance", "Tries fsync before ntsync.", false, P::fsyncFirst, P::setFsyncFirst, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.sync_fallback", "Fall back when sync fails", "performance", "Uses a slower method if fast sync fails.", true, P::syncFallback, P::setSyncFallback, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.gamescope_realtime", "Real-time compositor", "performance", "Runs the compositor at real-time priority.", false, P::gamescopeRealtime, P::setGamescopeRealtime,
                synonyms = listOf("gamescope", "priority"), advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.no_xalia", "Skip Xalia", "performance", "Does not start the Xalia accessibility helper.", true, P::noXalia, P::setNoXalia, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.proot_no_seccomp", "proot without seccomp", "performance", "Runs the guest without seccomp filtering.", false, P::prootNoSeccomp, P::setProotNoSeccomp, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.proot_fast_path", "proot fast path", "performance", "Faster system calls in the guest.", true, P::prootFastPath, P::setProotFastPath, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.native_userland", "Native userland", "performance", "Uses the native userland build.", false, P::nativeUserland, P::setNativeUserland, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.cursor_composite", "Composite the cursor", "performance", "Draws the cursor into the frame.", false, P::cursorComposite, P::setCursorComposite, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.tu_sysmem", "Turnip system memory", "performance", "Adreno driver memory mode.", true, P::tuSysmem, P::setTuSysmem, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.gl_thread", "OpenGL thread", "performance", "Runs OpenGL on its own thread.", true, P::glThread, P::setGlThread, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.no_gl_error", "Skip OpenGL error checks", "performance", "Faster OpenGL, fewer checks.", true, P::noGlError, P::setNoGlError, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.mangoapp", "Mangoapp overlay process", "performance", "Runs the overlay helper.", true, P::mangoapp, P::setMangoapp, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.zink_lazy", "Zink lazy descriptors", "performance", "Zink descriptor mode.", true, P::zinkLazy, P::setZinkLazy, advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.vk_bridge_safe", "Vulkan bridge: safe mode", "performance", "Uses the safer Vulkan bridge path (Mali phones).", true, P::vkBridgeSafe, P::setVkBridgeSafe,
                advanced = true, applies = Applies.NEXT_SESSION),
            bool("perf.steam_gpu_drawing", "Steam window on the GPU", "performance", "Lets the Steam window use the GPU (not on Adreno).", false,
                P::steamGpuCompositing, P::setSteamGpuCompositing, advanced = true, applies = Applies.NEXT_SESSION),

            // ---- Downloads
            choice("downloads.source", "Download source", "downloads", "Where Lanner downloads components from.", DownloadSource.MODE_AUTO,
                listOf(Option(DownloadSource.MODE_AUTO, "Automatic"), Option(DownloadSource.MODE_DIRECT, "Direct"),
                    Option(DownloadSource.MODE_MIRROR, "Mirror"), Option(DownloadSource.MODE_CUSTOM, "Custom prefix")),
                DownloadSource::mode, DownloadSource::setMode, synonyms = listOf("mirror", "github", "china", "slow download"), rebuildsUi = true),
            choice("downloads.mirror", "Mirror", "downloads", "Which mirror to use when the source is Mirror.", DownloadSource.MIRRORS.first().host,
                DownloadSource.MIRRORS.map { Option(it.host, it.host) }, DownloadSource::mirror, DownloadSource::setMirror, advanced = true, rebuildsUi = true),
            text("downloads.prefix", "Custom download prefix", "downloads", "Address put in front of download links when the source is Custom.", "",
                DownloadSource::custom, { c, v -> DownloadSource.setCustom(c, v); null }, synonyms = listOf("proxy url"), advanced = true),
            text("downloads.proxy", "Download proxy", "downloads", "host:port of an HTTP proxy for downloads; empty for none.", "",
                DownloadSource::proxyHostPort, { c, v -> DownloadSource.setProxy(c, v); null }, synonyms = listOf("vpn"), advanced = true),

            // ---- Logs and remote control
            Setting("diag.logs", "Save logs", "diagnostics", "Keeps logs of each session so problems can be looked into.", SettingType.BOOL, true,
                { c -> P.logsEnabled(c) }, { c, v -> if (P.setLogsEnabled(c, v as Boolean)) null else "Android refused to save the logging change" },
                synonyms = listOf("logging", "debug", "diagnostics")),
            bool("diag.game_debug_logs", "Game debug logs", "diagnostics", "Verbose logs from the game itself; needs Save logs.", false,
                { c -> P.gameDebugLogsEnabled(c) }, { c, v -> P.setGameDebugLogsEnabled(c, v) }, advanced = true, applies = Applies.NEXT_SESSION),
            bool("diag.enhanced", "Extra diagnostics for the next session", "diagnostics", "Collects extra evidence in the next session.", false,
                EnhancedDiagnostics::isArmed, { c, v -> EnhancedDiagnostics.setArmed(c, v) }, advanced = true, applies = Applies.NEXT_SESSION),
            bool("diag.graphics_logs", "Detailed graphics logs", "diagnostics", "Large logs of graphics calls.", false,
                P::detailedGraphicsLogs, P::setDetailedGraphicsLogs, advanced = true, applies = Applies.NEXT_SESSION),
            bool("diag.vac", "Steam anti-cheat diagnostics", "diagnostics", "Extra logs for VAC problems.", false,
                P::vacDiagnostics, P::setVacDiagnostics, advanced = true, applies = Applies.NEXT_SESSION),
            bool("diag.storage_diagnostics", "Storage diagnostics", "diagnostics", "Extra logs for storage problems.", false,
                P::storageDiagnosticsEnabled, P::setStorageDiagnosticsEnabled, advanced = true),
            bool("diag.telemetry_auto", "Share anonymous session numbers", "diagnostics", "Sends frame-rate summaries when a session ends.", true,
                P::telemetryAuto, P::setTelemetryAuto, synonyms = listOf("analytics", "privacy"), advanced = true),
            bool("diag.telemetry_upload", "Upload logs to my GitHub repository", "diagnostics", "Sends each session's telemetry to the repository below.", false,
                TelemetryUploadSettings::enabled, { c, v ->
                    TelemetryUploadSettings.setEnabled(c, v)
                    if (v) com.droiddeck.launcher.telemetry.TelemetryUploader.settingsChanged(c)
                }, synonyms = listOf("github", "telemetry", "upload")),
            text("diag.telemetry_repo", "Telemetry repository", "diagnostics", "owner/name of the repository that receives uploads.", TelemetryUploadSettings.DEFAULT_REPO,
                TelemetryUploadSettings::repo, { c, v -> if (TelemetryUploadSettings.setRepo(c, v)) null else "not a valid owner/name repository" }, advanced = true),
            text("diag.telemetry_token", "Telemetry token", "diagnostics", "GitHub token used for uploads. Write-only: it is never shown.", "",
                { c -> if (TelemetryUploadSettings.hasToken(c)) "set" else "" },
                { c, v -> if (v.isBlank()) { TelemetryUploadSettings.clearToken(c); null } else if (TelemetryUploadSettings.setToken(c, v)) null else "not a valid token" },
                secret = true, advanced = true, note = "Write-only; an empty value forgets the token"),
            Setting(KADB_INSTALL, "Install updates over Wireless debugging", "diagnostics",
                "Installs app updates with no prompt while the phone is idle and charging.", SettingType.BOOL, false,
                KadbInstaller::enabled, { c, v -> KadbInstaller.setEnabled(c, v as Boolean); null },
                synonyms = listOf("update", "adb"), advanced = true, phoneOnly = WIDENS_REMOTE),
            Setting(DEBUGGING_TOOLS, "Debugging tools (guest shell)", "diagnostics",
                "Lets commands run inside the game's Linux guest and as the app. While it is on, Lanner's notification says so. " +
                    "Only the phone can switch it, and on release builds it switches itself off after a while.",
                SettingType.BOOL, false, AgentAccess::commandsEnabled,
                { c, v -> AgentAccess.setCommandsEnabled(c, v as Boolean); AgentRemote.refreshNotice(c); null },
                synonyms = listOf("shell", "guest", "adb", "developer"), advanced = true, phoneOnly = WIDENS_REMOTE),
            Setting(REMOTE_CONTROL, "Remote control", "diagnostics", "Lets Claude's server send signed commands to this phone.", SettingType.BOOL, false,
                AgentRemote::enabled, { _, _ -> "phone only" }, phoneOnly = KILL_SWITCH, synonyms = listOf("claude", "agent", "remote")),
            Setting(REMOTE_PAIRING, "Pair with Claude", "diagnostics", "Pairs or forgets the server that may send remote commands.", SettingType.ACTION, false,
                RemotePairing::paired, { _, _ -> "phone only" }, phoneOnly = KILL_SWITCH, synonyms = listOf("claude", "pair", "code", "remote")),
            bool("diag.remote_pip", "Let Claude work in a small window", "diagnostics", "Remote sessions may run in a small window while you use another app.", true,
                RemotePip::enabled, RemotePip::setEnabled, synonyms = listOf("pip", "picture in picture", "claude"), advanced = true),
            bool("diag.lab_agent", "Lab agent", "diagnostics", "Runs CPU test jobs from Claude's server while the phone is idle on the charger.", false,
                LabAgentControl::enabled, LabAgentControl::setEnabled, synonyms = listOf("benchmark", "claude", "jobs"), advanced = true),
        ) + experiments()
    }

    private val byId: Map<String, Setting> by lazy { all.associateBy { it.id } }

    fun find(id: String): Setting? = byId[id]

    fun section(id: String): Section = sections.first { it.id == id }
}
