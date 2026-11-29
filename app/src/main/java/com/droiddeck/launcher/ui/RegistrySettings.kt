package com.droiddeck.launcher.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.settings.Applies
import com.droiddeck.launcher.settings.Setting
import com.droiddeck.launcher.settings.SettingType
import com.droiddeck.launcher.settings.SettingsLink
import com.droiddeck.launcher.settings.SettingsRegistry
import com.droiddeck.launcher.settings.SettingsSearch

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/**
 * The Settings tab, generated from [SettingsRegistry]: a search box on top, one group per section, advanced
 * settings and the Experiments section folded away. A deep link (lanner://settings/<id>) scrolls to the setting
 * and highlights it for a few seconds; a long press on a setting copies its web link.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RegistrySettings(host: MenuHost) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext
    var query by rememberSaveable { mutableStateOf("") }
    var version by remember { mutableStateOf(0) }
    var highlighted by remember { mutableStateOf<String?>(null) }
    val open = remember { mutableStateMapOf<String, Boolean>() }
    val focus = SetupTabs.focusSetting
    LaunchedEffect(focus) {
        if (focus == null) return@LaunchedEffect
        SetupTabs.focusSetting = null
        val target = SettingsRegistry.find(focus) ?: return@LaunchedEffect
        query = ""
        open["sec:${target.section}"] = true
        if (target.advanced) open["adv:${target.section}"] = true
        highlighted = focus
        kotlinx.coroutines.delay(4_500)
        if (highlighted == focus) highlighted = null
    }
    val changed: (Setting) -> Unit = { s ->
        version++
        if (s.rebuildsUi) ctx.activity()?.recreate()
    }
    OutlinedTextField(
        query, { query = it }, singleLine = true,
        placeholder = { Text(stringResource(R.string.settings_search_hint)) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp).testTag("settings-search"),
    )
    val searching = query.isNotBlank()
    if (searching) {
        val found = remember(query) { SettingsSearch.search(SettingsRegistry.all, query) { it.titleOf(app) } }
        if (found.isEmpty()) Note(stringResource(R.string.settings_none_found, query.trim()))
        else SettingsGroup("${found.size} found") { Rows(host, found, highlighted, version, changed) }
        return
    }
    for (section in SettingsRegistry.sections) {
        val items = SettingsRegistry.all.filter { it.section == section.id }
        if (items.isEmpty()) continue
        val main = items.filter { !it.advanced || section.folded }
        val advanced = items.filter { it.advanced && !section.folded }
        if (section.folded && open["sec:${section.id}"] != true) {
            Text(
                "${section.title} (${items.size}) ▸", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().clickable { open["sec:${section.id}"] = true }.padding(horizontal = 14.dp, vertical = 14.dp),
            )
            continue
        }
        SettingsGroup(section.title) {
            Rows(host, main, highlighted, version, changed)
            if (advanced.isNotEmpty()) {
                val shown = open["adv:${section.id}"] == true
                Text(
                    stringResource(R.string.settings_advanced) + (if (shown) " ▴" else " ▾"), fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().clickable { open["adv:${section.id}"] = !shown }.padding(horizontal = 14.dp, vertical = 12.dp),
                )
                if (shown) Rows(host, advanced, highlighted, version, changed)
            }
        }
    }
}

@Composable
private fun Rows(host: MenuHost, items: List<Setting>, highlighted: String?, version: Int, changed: (Setting) -> Unit) {
    for (s in items) {
        // The remote-control switch and its pairing are one phone-only block (the kill switch).
        if (s.id == SettingsRegistry.REMOTE_PAIRING && items.any { it.id == SettingsRegistry.REMOTE_CONTROL }) continue
        Item(host, s, s.id == highlighted || (s.id == SettingsRegistry.REMOTE_CONTROL && highlighted == SettingsRegistry.REMOTE_PAIRING), version, changed)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Item(host: MenuHost, s: Setting, highlighted: Boolean, version: Int, changed: (Setting) -> Unit) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext
    val request = remember { BringIntoViewRequester() }
    LaunchedEffect(highlighted) {
        if (highlighted) { kotlinx.coroutines.delay(350); runCatching { request.bringIntoView() } }
    }
    val tint by animateColorAsState(
        if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f) else Color.Transparent, tween(400), label = "setting-highlight",
    )
    val copyLink = {
        (app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("setting", SettingsLink.web(s.id)))
        Toast.makeText(app, R.string.settings_link_copied, Toast.LENGTH_SHORT).show()
    }
    Column(Modifier.fillMaxWidth().bringIntoViewRequester(request).background(tint).testTag("registry-${s.id}")
        .combinedClickable(onLongClick = { copyLink() }, onClick = {})) {
        val title = s.titleOf(app)
        val hint = s.description + when (s.applies) {
            Applies.NEXT_SESSION -> " Applies to the next game session."
            Applies.SYSTEM_DIALOG -> s.note?.let { " $it." }.orEmpty()
            else -> ""
        }
        val value = remember(version, s.id) { s.read(app) }
        val apply: (Any?) -> Unit = { raw ->
            val v = s.coerce(raw)
            val failure = if (v == null) "Not a valid value" else runCatching { s.write(app, v) }.getOrElse { it.message ?: "failed" }
            if (failure != null) Toast.makeText(app, failure, Toast.LENGTH_SHORT).show() else changed(s)
        }
        when {
            s.id == SettingsRegistry.REMOTE_CONTROL -> RemoteControlRows(host)
            s.type == SettingType.BOOL -> ToggleRow(host, s.id, title, hint, value as? Boolean ?: false) { apply(it) }
            s.type == SettingType.CHOICE -> ChoiceRow(host, s.id, title, hint, s.options.map { it.value to it.label }, value?.toString().orEmpty()) { apply(it) }
            s.type == SettingType.INT || s.type == SettingType.TEXT -> {
                var text by remember(version, s.id) { mutableStateOf(if (s.secret) "" else value?.toString().orEmpty()) }
                SettingsRow(title, hint, stacked = true) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            text, { text = it }, singleLine = true, modifier = Modifier.weight(1f).testTag("setting-${s.id}"),
                            placeholder = if (s.secret) ({ Text(if (value == "set") "••••••" else "") }) else null,
                            visualTransformation = if (s.secret) PasswordVisualTransformation() else VisualTransformation.None,
                            keyboardOptions = KeyboardOptions(keyboardType = if (s.type == SettingType.INT) KeyboardType.Number else KeyboardType.Text),
                        )
                        SecondaryButton(stringResource(R.string.settings_save), compact = true) {
                            apply(if (s.type == SettingType.INT) text.trim().toIntOrNull() else text.trim())
                        }
                    }
                }
            }
            else -> Unit
        }
    }
}
