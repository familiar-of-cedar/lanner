package com.droiddeck.launcher.direct

import com.droiddeck.launcher.session.GamePacing
import java.util.Locale

/**
 * Lanner Direct: one place decides how many frames a second the engine delivers (docs/direct/pacing-1.md).
 *
 * The host picks a frame target from the power state (Performance, 120, while charging; Battery, 60, on the battery, the
 * two profiles lab 4 settled for the container path) and everything follows it: the engine's frame limiter (the game's own
 * `fps_limit` is overridden in the engine, never in the user's settings.save), the display (window and surface frame-rate
 * requests, [Requests]), and the thermal governor that steps 120 down to 60 before the phone throttles. This file has no
 * Android types, so all of it is unit-tested off the phone (DirectPacingTest); the activity side is
 * `app/src/direct/.../DirectPacingHost.kt`.
 *
 * Switches, all in `--es direct_env "K=V;K=V"`:
 *
 * | switch | values | default |
 * |---|---|---|
 * | `DROIDDECK_DIRECT_FPS_TARGET` | `auto` (power state), `performance`, `battery`, a number, `off` (stock: the game's own limit, no display request) | `auto` |
 * | `DROIDDECK_DIRECT_PERFORMANCE_FPS`, `DROIDDECK_DIRECT_BATTERY_FPS` | the two profiles' rates | 120, 60 |
 * | `DROIDDECK_DIRECT_FPS_CLAMP` | `force` (the target replaces the game's limit), `min` (a ceiling), `off` | `force` |
 * | `DROIDDECK_DIRECT_REFRESH_REQUESTS` | `all`, `none`, or a list of `rate,mode,touch,surface` | `all` |
 * | `DROIDDECK_DIRECT_REFRESH_STRATEGY` | `seamless` (`CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS`), `always` | `seamless` |
 * | `DROIDDECK_DIRECT_REFRESH_COMPAT` | `default` (the layer is an explicit-default vote: no touch boost), `fixed` (fixed source) | `default` |
 * | `DROIDDECK_DIRECT_THERMAL` | `on`, `off` | `on` |
 * | `DROIDDECK_DIRECT_SWAPPY`, `..._PACER`, `..._PACER_MARGIN_US`, `..._SWAPPY_INTERVAL`, `..._ADPF` | the engine's (direct_pacing_target.py) | Swappy `off`, pacer `auto`, the rest unset |
 * | `DROIDDECK_DIRECT_FRAMELOG` | `1`/`on` (a folder under `logs/frames/`) or a folder | off |
 * | `DROIDDECK_DIRECT_REFRESH_HZ` | the old lab switch: a number is the same as `FPS_TARGET=<n>` for the display, with the clamp off | unset |
 */
object DirectPacing {
    const val ENV_TARGET = "DROIDDECK_DIRECT_FPS_TARGET"
    const val ENV_PERFORMANCE = "DROIDDECK_DIRECT_PERFORMANCE_FPS"
    const val ENV_BATTERY = "DROIDDECK_DIRECT_BATTERY_FPS"
    const val ENV_CLAMP = "DROIDDECK_DIRECT_FPS_CLAMP"
    const val ENV_REQUESTS = "DROIDDECK_DIRECT_REFRESH_REQUESTS"
    const val ENV_STRATEGY = "DROIDDECK_DIRECT_REFRESH_STRATEGY"
    const val ENV_COMPAT = "DROIDDECK_DIRECT_REFRESH_COMPAT"
    const val ENV_THERMAL = "DROIDDECK_DIRECT_THERMAL"
    const val ENV_SWAPPY = "DROIDDECK_DIRECT_SWAPPY"
    const val ENV_PACER = "DROIDDECK_DIRECT_PACER"
    const val ENV_FRAMELOG = "DROIDDECK_DIRECT_FRAMELOG"
    const val ENV_REFRESH_HZ = "DROIDDECK_DIRECT_REFRESH_HZ"
    /** Set by the launcher for the engine process: what [ENV_TARGET] meant (`auto`, `performance`, `battery`, `fixed`, `off`). */
    const val ENV_PROFILE = "DROIDDECK_DIRECT_FPS_PROFILE"

    const val DEFAULT_PERFORMANCE = 120
    const val DEFAULT_BATTERY = 60

    enum class Profile { AUTO, PERFORMANCE, BATTERY, FIXED, OFF }

    /** What the switch asks for: a [profile] and, for [Profile.FIXED], its [fixed] rate. */
    class Setting(val profile: Profile, val fixed: Int = 0)

    fun rate(text: String?, name: String, default: Int): Int {
        val t = text?.trim().orEmpty()
        if (t.isEmpty()) return default
        val n = t.toIntOrNull()
        if (n == null || n !in 10..240) throw IllegalArgumentException("$name=$text is not a frame rate between 10 and 240")
        return n
    }

    /** Parses [ENV_TARGET]. Unset or empty is `auto`. A bad value is refused with the reason, so a typo cannot silently run at the wrong rate. */
    fun setting(text: String?): Setting {
        val t = text?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (t) {
            "", "auto" -> Setting(Profile.AUTO)
            "performance", "perf" -> Setting(Profile.PERFORMANCE)
            "battery" -> Setting(Profile.BATTERY)
            "off", "stock", "none", "0" -> Setting(Profile.OFF)
            else -> {
                val n = t.toIntOrNull()
                if (n == null || n !in 10..240) {
                    throw IllegalArgumentException("$ENV_TARGET=$text is not auto, performance, battery, off or a frame rate between 10 and 240")
                }
                Setting(Profile.FIXED, n)
            }
        }
    }

    /** The profile's target for the power state, or null for [Profile.OFF]. */
    fun profileTarget(setting: Setting, plugged: Boolean, performance: Int = DEFAULT_PERFORMANCE, battery: Int = DEFAULT_BATTERY): Int? = when (setting.profile) {
        Profile.AUTO -> if (plugged) performance else battery
        Profile.PERFORMANCE -> performance
        Profile.BATTERY -> battery
        Profile.FIXED -> setting.fixed
        Profile.OFF -> null
    }

    /** The target in force: the profile's, lowered to the thermal governor's step when it has stepped down. */
    fun effective(profile: Int?, thermalCap: Int?): Int? =
        if (profile == null) null else if (thermalCap != null && thermalCap in 1 until profile) thermalCap else profile

    /** Whether the thermal governor applies: only a target above the Battery rate can step down to it. */
    fun thermalLadder(top: Int, battery: Int): List<Int> = if (top > battery) listOf(top, battery) else listOf(top)

    /** The thermal governor for [top]: the container path's [GamePacing.Governor] with a ladder of 120 then 60 (no 40 or 30 here). */
    fun thermalGovernor(top: Int, battery: Int = DEFAULT_BATTERY): GamePacing.Governor =
        GamePacing.Governor(top, steps = thermalLadder(top, battery).drop(1))

    fun thermalOn(text: String?): Boolean = when (text?.trim()?.lowercase(Locale.ROOT)) {
        null, "", "on", "1", "true" -> true
        "off", "0", "false" -> false
        else -> throw IllegalArgumentException("$ENV_THERMAL=$text is not on or off")
    }

    // ---- display requests ---------------------------------------------------------------------------------------------

    /**
     * Which of the display requests to make for a target (the lab separates them with one run per arm):
     * [rate] = `WindowManager.LayoutParams.preferredRefreshRate`, [mode] = `preferredDisplayModeId`,
     * [touch] = `Window.setFrameRateBoostOnTouchEnabled(false)` (Android 15; a touch no longer lifts the panel above the vote),
     * [surface] = `Surface.setFrameRate` on the game's surface. (`preferredMin/MaxDisplayRefreshRate` are hidden API: not used.)
     */
    data class Requests(val rate: Boolean, val mode: Boolean, val touch: Boolean, val surface: Boolean) {
        val any get() = rate || mode || touch || surface
        override fun toString() = listOf("rate" to rate, "mode" to mode, "touch" to touch, "surface" to surface)
            .filter { it.second }.joinToString(",") { it.first }.ifEmpty { "none" }
    }

    fun requests(text: String?): Requests {
        val t = text?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (t.isEmpty() || t == "all") return Requests(rate = true, mode = true, touch = true, surface = true)
        if (t == "none" || t == "off") return Requests(false, false, false, false)
        val parts = t.split(',', '+', ' ').filter { it.isNotBlank() }.toSet()
        val bad = parts - setOf("rate", "mode", "touch", "surface")
        if (bad.isNotEmpty()) throw IllegalArgumentException("$ENV_REQUESTS=$text: unknown request ${bad.joinToString()} (use all, none, or rate, mode, touch, surface)")
        return Requests("rate" in parts, "mode" in parts, "touch" in parts, "surface" in parts)
    }

    /** `Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS` (0) or `_ALWAYS` (1). */
    fun strategy(text: String?): Int = when (text?.trim()?.lowercase(Locale.ROOT)) {
        null, "", "seamless" -> 0
        "always" -> 1
        else -> throw IllegalArgumentException("$ENV_STRATEGY=$text is not seamless or always")
    }

    /** `Surface.FRAME_RATE_COMPATIBILITY_DEFAULT` (0) or `_FIXED_SOURCE` (1). Default: the explicit-default vote, which SurfaceFlinger does not touch-boost. */
    fun compat(text: String?): Int = when (text?.trim()?.lowercase(Locale.ROOT)) {
        null, "", "default" -> 0
        "fixed", "fixed_source" -> 1
        else -> throw IllegalArgumentException("$ENV_COMPAT=$text is not default or fixed")
    }

    class ModeInfo(val id: Int, val width: Int, val height: Int, val hz: Float)

    /**
     * The display mode to ask for: the one at [hz] (within 0.5 Hz) with the current mode's resolution, or null when the panel has none
     * (an LTPO panel that steps continuously, or a rate it cannot do). Never changes the resolution.
     */
    fun pickMode(modes: List<ModeInfo>, current: ModeInfo, hz: Float): ModeInfo? =
        modes.filter { it.width == current.width && it.height == current.height && kotlin.math.abs(it.hz - hz) < 0.5f }
            .minByOrNull { kotlin.math.abs(it.hz - hz) }

    // ---- what the engine's environment gets -----------------------------------------------------------------------------

    /** [env] is what to add to the user's own switches: it replaces their [ENV_TARGET] and [ENV_FRAMELOG] (resolved to a number and a folder), and holds defaults only for keys they did not set. */
    class Launch(val setting: Setting, val target: Int?, val env: Map<String, String>)

    /**
     * Resolves the user's switches ([extra], `direct_env`) and the power state into what the engine needs: the numeric
     * target, its clamp, the pacer, Swappy off (the lab found Swappy holds the swap interval at the refresh period captured when
     * the swapchain was created, and Godot re-creates the swapchain when the game applies its display settings, after it set its
     * frame limit), the frame-log folder, and the profile for the activity's runtime switching. Every key the user set stays theirs
     * except the target. The old lab switch [ENV_REFRESH_HZ] alone means a fixed target with the clamp off (display request only).
     */
    fun launch(extra: Map<String, String>, plugged: Boolean, logsDir: java.io.File, nowStamp: String): Launch {
        val legacyHz = extra[ENV_REFRESH_HZ]?.toFloatOrNull()?.takeIf { it > 0f }
        val legacyOnly = legacyHz != null && extra[ENV_TARGET].isNullOrBlank()
        val setting = if (legacyOnly) Setting(Profile.FIXED, legacyHz!!.toInt().coerceIn(10, 240)) else setting(extra[ENV_TARGET])
        val performance = rate(extra[ENV_PERFORMANCE], ENV_PERFORMANCE, DEFAULT_PERFORMANCE)
        val battery = rate(extra[ENV_BATTERY], ENV_BATTERY, DEFAULT_BATTERY)
        requests(extra[ENV_REQUESTS]); strategy(extra[ENV_STRATEGY]); compat(extra[ENV_COMPAT]); thermalOn(extra[ENV_THERMAL])
        val target = profileTarget(setting, plugged, performance, battery)
        val env = linkedMapOf<String, String>()
        env[ENV_PROFILE] = setting.profile.name.lowercase(Locale.ROOT)
        env[ENV_TARGET] = (target ?: 0).toString()
        if (target != null) {
            env[ENV_PERFORMANCE] = performance.toString()
            env[ENV_BATTERY] = battery.toString()
            fun default(key: String, value: String) { if (extra[key] == null) env[key] = value }
            default(ENV_CLAMP, if (legacyOnly) "off" else "force")
            default(ENV_SWAPPY, "off")
            default(ENV_PACER, "auto")
        }
        val log = extra[ENV_FRAMELOG]?.trim().orEmpty()
        if (log.isNotEmpty()) {
            val word = log.lowercase(Locale.ROOT)
            env[ENV_FRAMELOG] = when (word) {
                "1", "on", "true" -> java.io.File(logsDir, "frames/$nowStamp").path
                "0", "off", "false" -> ""
                else -> log
            }
        }
        return Launch(setting, target, env)
    }

    /** True when the battery intent says a charger is attached (`BatteryManager.EXTRA_PLUGGED` is not 0). */
    fun plugged(extraPlugged: Int): Boolean = extraPlugged != 0

    /** The single log line for a target decision, the same words in logcat and in the lab's notes. */
    fun line(why: String, target: Int?, profile: Int?, thermalCap: Int?, plugged: Boolean?): String =
        "frame target ${target ?: "off"} fps ($why; profile ${profile ?: "off"}, thermal cap ${thermalCap ?: "none"}, " +
            "power ${when (plugged) { true -> "plugged"; false -> "battery"; null -> "unknown" }})"
}
