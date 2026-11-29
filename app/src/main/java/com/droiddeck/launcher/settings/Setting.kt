package com.droiddeck.launcher.settings

import android.content.Context

enum class SettingType { BOOL, CHOICE, INT, TEXT, ACTION }

/** When a change takes effect. [RESTART_APP] and [SYSTEM_DIALOG] are said in the remote reply. */
enum class Applies { NOW, NEXT_SESSION, RESTART_APP, SYSTEM_DIALOG }

class Option(val value: String, val label: String)

class Section(val id: String, val title: String, val folded: Boolean = false)

/** One setting, described once: the screens, the search, the deep links and the remote methods are all generated from this. */
class Setting(
    val id: String,
    val title: String,
    val section: String,
    val description: String,
    val type: SettingType,
    val default: Any?,
    val read: (Context) -> Any?,
    val write: (Context, Any) -> String?,
    val options: List<Option> = emptyList(),
    val min: Int = 0,
    val max: Int = Int.MAX_VALUE,
    val synonyms: List<String> = emptyList(),
    val advanced: Boolean = false,
    /** Non-null: only the person on the phone may change it; the reason is shown on the phone and in the remote reply. */
    val phoneOnly: String? = null,
    val applies: Applies = Applies.NOW,
    val note: String? = null,
    val secret: Boolean = false,
    /** The Lanner screen caches this value: it is rebuilt after a change. */
    val rebuildsUi: Boolean = false,
    val titleRes: Int? = null,
) {
    val remote: Boolean get() = phoneOnly == null

    fun titleOf(context: Context): String = titleRes?.let { runCatching { context.getString(it) }.getOrNull() } ?: title

    /** The value as the remote methods print it; secrets never leave the phone. */
    fun shown(context: Context): Any? = runCatching { read(context) }.getOrNull().let { value ->
        if (secret) (if ((value as? String).isNullOrEmpty()) "unset" else "set") else value
    }

    /** [raw] as this setting's value, or null when it doesn't fit (a bad choice, an int out of range). */
    fun coerce(raw: Any?): Any? = when (type) {
        SettingType.BOOL -> when (raw) {
            is Boolean -> raw
            is Number -> when (raw.toInt()) { 1 -> true; 0 -> false; else -> null }
            is String -> when (raw.trim().lowercase()) { "true", "on", "1", "yes" -> true; "false", "off", "0", "no" -> false; else -> null }
            else -> null
        }
        SettingType.CHOICE -> raw?.takeIf { it !is Boolean && it !is Map<*, *> }?.toString()?.takeIf { v -> options.any { it.value == v } }
        SettingType.INT -> when (raw) {
            is Number -> raw.toDouble().takeIf { it == Math.floor(it) }?.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }?.takeIf { it in min..max && (options.isEmpty() || options.any { o -> o.value == it.toString() }) }
        SettingType.TEXT -> (raw as? String)?.takeIf { it.length <= MAX_TEXT }
        SettingType.ACTION -> null
    }

    fun accepts(): String = when (type) {
        SettingType.BOOL -> "true or false"
        SettingType.CHOICE -> options.joinToString(" | ") { it.value }
        SettingType.INT -> if (options.isNotEmpty()) options.joinToString(" | ") { it.value } else "a whole number from $min to ${if (max == Int.MAX_VALUE) "any" else max.toString()}"
        SettingType.TEXT -> "text up to $MAX_TEXT characters"
        SettingType.ACTION -> "nothing (done on the phone)"
    }

    companion object { const val MAX_TEXT = 2000 }
}
