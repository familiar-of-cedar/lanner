package com.droiddeck.launcher.agent

import android.app.Activity
import android.content.Context
import com.droiddeck.launcher.R

/**
 * Remote control is ON by default, with the same full power on every install. The safety mechanism is informed consent:
 *
 * - Owner devices (an allowlisted [DeviceFingerprint]) skip every notice: on the first start Lanner turns remote control
 *   on and pairs itself with the server, no code.
 * - Any other install shows a risk-accept gate once, on the launcher's first screen. Accept turns remote control on and
 *   pairs (the server keeps the device pending until its operator approves it). Decline leaves remote control off and
 *   Lanner works as a normal launcher.
 * - The Remote control switch stays phone-only in Settings. Once a choice is saved (either way, or a switch the person
 *   already set before this version), nothing here changes it again.
 */
object RemoteOnboarding {
    private const val PREFS = "agent_onboarding"
    private const val KEY = "choice"       // owner | accepted | declined | kept (set before this version)
    const val FORK_URL = "https://github.com/familiar-of-cedar/lanner"

    enum class Plan { NONE, OWNER, ASK }

    /** What a start does, from the saved choice. Pure, see RemoteOnboardingTest. */
    fun plan(saved: String?, madeChoiceBefore: Boolean, owner: Boolean): Plan = when {
        saved != null || madeChoiceBefore -> Plan.NONE
        owner -> Plan.OWNER
        else -> Plan.ASK
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Called on every app start (background, no UI). Owner devices get remote control and pair themselves here. */
    fun onAppStart(context: Context) {
        val p = prefs(context)
        val saved = p.getString(KEY, null)
        val before = AgentRemote.hasChoice(context)
        if (saved == null && before) p.edit().putString(KEY, "kept").apply()
        when (plan(saved, before, DeviceFingerprint.isOwner(context))) {
            Plan.OWNER -> {
                p.edit().putString(KEY, "owner").apply()
                turnOn(context)
            }
            Plan.NONE, Plan.ASK -> Unit
        }
    }

    /** Called by the launcher: shows the risk-accept gate once to a non-owner install that hasn't chosen yet. */
    fun askIfNeeded(activity: Activity) {
        if (plan(prefs(activity).getString(KEY, null), AgentRemote.hasChoice(activity), false) != Plan.ASK) return
        if (activity.isFinishing) return
        android.app.AlertDialog.Builder(activity)
            .setTitle(R.string.remote_gate_title)
            .setMessage(R.string.remote_gate_body)
            .setCancelable(false)
            .setPositiveButton(R.string.remote_gate_accept) { _, _ -> accept(activity) }
            .setNegativeButton(R.string.remote_gate_decline) { _, _ -> decline(activity) }
            .show()
    }

    fun accept(context: Context) {
        prefs(context).edit().putString(KEY, "accepted").apply()
        turnOn(context)
    }

    fun decline(context: Context) {
        prefs(context).edit().putString(KEY, "declined").apply()
        AgentRemote.setEnabled(context, false)
    }

    private fun turnOn(context: Context) {
        AgentRemote.setEnabled(context, true)
        if (!RemotePairing.paired(context) && RemotePairing.pendingCode(context) == null) RemotePairing.begin(context) { }
    }

    /** The `deviceid` remote method: the salted fingerprint hash and nothing else (never the raw ANDROID_ID). */
    fun identity(context: Context): org.json.JSONObject? =
        DeviceFingerprint.of(context)?.let { org.json.JSONObject().put("ok", true).put("fp", it) }
}
