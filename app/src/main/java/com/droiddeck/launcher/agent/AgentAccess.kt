package com.droiddeck.launcher.agent

import android.content.Context
import com.droiddeck.launcher.BuildConfig

object AgentAccess {
    const val MAX_REQUEST_CHARS = 256 * 1024
    private const val PREFS = "agent"
    private const val KEY_COMMANDS = "commands"
    private const val KEY_SINCE = "commands_since"
    private const val KEY_BOOT = "commands_boot"

    /** On a release build Debugging tools switch themselves off after this long (or at the next reboot). */
    const val MAX_ON_MS = 8 * 60 * 60_000L

    const val PROTECTED_PREFS = PREFS

    /**
     * Never writable through the bridge's prefs command: the debugging switch, the owner's remote-control kill switch
     * and pairing, and the switch for installs with no prompt.
     */
    val PROTECTED_FILES = setOf(PREFS, "agent_remote", "agent_remote_pair", "kadb_install")

    /**
     * Whether Debugging tools that were switched on at [sinceMs] (boot number [bootThen]) have run out at [nowMs]. Pure.
     * Never on a lab build, which the lab runner keeps on for hours across reboots on purpose. [sinceMs] 0 means the
     * switch was set with no stamp (older build, or a test rig writing the preference): the clock starts when it is
     * first looked at, so the caller stamps it and asks again.
     */
    fun expired(lab: Boolean, sinceMs: Long, bootThen: Int, nowMs: Long, bootNow: Int, maxMs: Long = MAX_ON_MS): Boolean {
        if (lab || sinceMs <= 0L) return false
        if (nowMs < sinceMs) return true // the clock went backwards: don't trust it
        if (bootThen != bootNow) return true
        return nowMs - sinceMs >= maxMs
    }

    fun commandsAllowed(context: Context): Boolean = commandsEnabled(context)

    fun commandsEnabled(context: Context): Boolean {
        val p = prefs(context)
        if (!p.getBoolean(KEY_COMMANDS, false)) return false
        var since = p.getLong(KEY_SINCE, 0L)
        if (since <= 0L && !BuildConfig.LAB_BUILD) {
            since = System.currentTimeMillis()
            p.edit().putLong(KEY_SINCE, since).putInt(KEY_BOOT, bootCount(context)).apply()
        }
        if (!expired(BuildConfig.LAB_BUILD, since, p.getInt(KEY_BOOT, bootCount(context)), System.currentTimeMillis(), bootCount(context))) return true
        android.util.Log.i("AgentAccess", "Debugging tools switched themselves off")
        setCommandsEnabled(context, false)
        return false
    }

    /** Only the phone's own settings screen calls this (and tests): a remote command is refused before it gets here. */
    fun setCommandsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_COMMANDS, enabled).apply {
            if (enabled) putLong(KEY_SINCE, System.currentTimeMillis()).putInt(KEY_BOOT, bootCount(context))
            else remove(KEY_SINCE).remove(KEY_BOOT)
        }.apply()
        if (!enabled) runCatching { AgentEnv.revoke(context) }
            .onFailure { android.util.Log.w("AgentAccess", "Could not finish clearing debugging experiments") }
    }

    /** Settings.Global.BOOT_COUNT: changes at every reboot; -1 when unreadable. */
    private fun bootCount(context: Context): Int =
        runCatching { android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1) }
            .getOrDefault(-1)

    fun requireCommands(context: Context) {
        if (!commandsAllowed(context)) throw AgentException(
            "AGENT_COMMANDS_DISABLED",
            "Debugging tools are off: turn on Setup > Diagnostics > Debugging tools on the device",
        )
    }

    fun requireStart(context: Context, request: org.json.JSONObject) {
        if (request.optString("mode") == "run") requireCommands(context)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

class AgentException(val code: String, message: String) : RuntimeException(message)
