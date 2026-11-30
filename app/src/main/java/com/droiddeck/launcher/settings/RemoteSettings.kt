package com.droiddeck.launcher.settings

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * settings.list / settings.get / settings.set over the signed remote channel, generated from [SettingsRegistry].
 * Only [SettingsRegistry.PHONE_ONLY_IDS] (the Remote control switch and its pairing, Debugging tools and Install
 * updates over Wireless debugging) refuse a remote change; that is checked here by id as well as by the setting's own
 * flag, and every refused attempt is logged like a change.
 */
object RemoteSettings {
    /** The UI rebuilds after a remote change of a setting the Lanner screen caches. */
    @Volatile var onChanged: ((Setting) -> Unit)? = null

    fun handle(context: Context, method: String, request: JSONObject): JSONObject = when (method) {
        "settings.list" -> list(context, request)
        "settings.get" -> get(context, request)
        "settings.set" -> set(context, request)
        else -> err("UNKNOWN_COMMAND", "unknown settings method $method")
    }

    fun describe(context: Context, s: Setting): JSONObject = JSONObject()
        .put("id", s.id).put("title", s.titleOf(context)).put("section", s.section).put("description", s.description)
        .put("type", s.type.name.lowercase()).put("default", s.default ?: JSONObject.NULL).put("value", s.shown(context) ?: JSONObject.NULL)
        .put("remote", s.remote).put("advanced", s.advanced).put("applies", s.applies.name.lowercase())
        .put("link", SettingsLink.app(s.id)).put("web", SettingsLink.web(s.id))
        .apply {
            if (s.options.isNotEmpty()) put("options", JSONArray(s.options.map { JSONObject().put("value", it.value).put("label", it.label) }))
            if (s.type == SettingType.INT) put("min", s.min).put("max", if (s.max == Int.MAX_VALUE) JSONObject.NULL else s.max)
            s.phoneOnly?.let { put("phoneOnlyReason", it) }
            s.note?.let { put("note", it) }
            if (s.secret) put("secret", true)
        }

    private fun list(context: Context, request: JSONObject): JSONObject {
        val query = request.optString("query")
        val section = request.optString("section")
        var found = SettingsSearch.search(SettingsRegistry.all, query) { it.titleOf(context) }
        if (section.isNotEmpty()) found = found.filter { it.section == section }
        if (request.optBoolean("remoteOnly")) found = found.filter { it.remote }
        return JSONObject().put("ok", true).put("count", found.size)
            .put("sections", JSONArray(SettingsRegistry.sections.map { JSONObject().put("id", it.id).put("title", it.title).put("folded", it.folded) }))
            .put("settings", JSONArray(found.map { describe(context, it) }))
    }

    private fun get(context: Context, request: JSONObject): JSONObject {
        val s = SettingsRegistry.find(request.optString("id")) ?: return unknown(request.optString("id"))
        return JSONObject().put("ok", true).put("setting", describe(context, s))
    }

    private fun set(context: Context, request: JSONObject): JSONObject {
        val id = request.optString("id")
        val s = SettingsRegistry.find(id) ?: return unknown(id)
        if (id in SettingsRegistry.PHONE_ONLY_IDS || !s.remote) {
            RemoteSettingsLog.refused(context, s, request.opt("value"))
            return err("PHONE_ONLY", "${s.title} can only be changed on the phone: ${s.phoneOnly ?: "kill switch"}")
        }
        if (s.type == SettingType.ACTION) return err("NOT_A_VALUE", "${s.title} is an action, not a value")
        if (!request.has("value")) return err("INVALID_REQUEST", "give \"value\" (${s.accepts()})")
        val value = s.coerce(request.opt("value").takeIf { it != JSONObject.NULL })
            ?: return err("INVALID_VALUE", "${s.title} takes ${s.accepts()}")
        val before = s.shown(context)
        val failure = runCatching { s.write(context, value) }.getOrElse { "${it.javaClass.simpleName}: ${it.message}" }
        if (failure != null) return err("SET_FAILED", failure)
        val after = s.shown(context)
        RemoteSettingsLog.record(context, s, before, after)
        runCatching { onChanged?.invoke(s) }
        val reply = JSONObject().put("ok", true).put("id", id).put("before", before ?: JSONObject.NULL).put("value", after ?: JSONObject.NULL)
            .put("applied", s.secret || after == value)
            .put("applies", s.applies.name.lowercase())
        s.note?.let { reply.put("note", it) }
        when (s.applies) {
            Applies.NEXT_SESSION -> reply.put("message", "saved; takes effect with the next game session")
            Applies.RESTART_APP -> reply.put("message", "saved; needs Lanner to restart")
            Applies.SYSTEM_DIALOG -> reply.put("message", "saved; Android may ask for a permission on the phone")
            Applies.NOW -> Unit
        }
        return reply
    }

    private fun unknown(id: String) = err("UNKNOWN_SETTING", "no setting '$id' (settings.list shows them)")

    internal fun err(code: String, message: String) =
        JSONObject().put("ok", false).put("error", JSONObject().put("code", code).put("message", message))
}

/** Every remote change is logged: a line in a file under the app's private storage and a session event. */
object RemoteSettingsLog {
    private const val FILE = "remote-settings.log"
    private const val MAX_BYTES = 256 * 1024

    fun file(context: Context) = java.io.File(context.noBackupFilesDir, FILE)

    fun record(context: Context, s: Setting, before: Any?, after: Any?) {
        val line = "${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())} " +
            "${s.id} $before -> $after"
        runCatching {
            val f = file(context)
            if (f.length() > MAX_BYTES) f.writeText(f.readLines().takeLast(500).joinToString("\n") + "\n")
            f.appendText(line + "\n")
        }
        android.util.Log.i("RemoteSettings", line)
        runCatching { com.droiddeck.launcher.session.SessionEvents.record("remote.setting_changed", mapOf("id" to s.id, "before" to before?.toString(), "after" to after?.toString())) }
    }

    /** A remote attempt to change a phone-only setting: refused, and written down. */
    fun refused(context: Context, s: Setting, wanted: Any?) {
        val line = "${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())} " +
            "${s.id} REFUSED remote change to $wanted (phone only)"
        runCatching {
            val f = file(context)
            if (f.length() > MAX_BYTES) f.writeText(f.readLines().takeLast(500).joinToString("\n") + "\n")
            f.appendText(line + "\n")
        }
        android.util.Log.w("RemoteSettings", line)
        runCatching { com.droiddeck.launcher.session.SessionEvents.record("remote.setting_refused", mapOf("id" to s.id, "wanted" to wanted?.toString())) }
    }

    fun lines(context: Context): List<String> = runCatching { file(context).readLines() }.getOrDefault(emptyList())
}
