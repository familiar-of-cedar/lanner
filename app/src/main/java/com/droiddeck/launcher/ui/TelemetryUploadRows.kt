package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import com.droiddeck.launcher.telemetry.TelemetryUploadSettings

/** Setup > Diagnostics: send each session's telemetry to the user's own GitHub repository. */
@Composable
internal fun TelemetryUploadRows(host: MenuHost) {
    val ctx = LocalContext.current.applicationContext
    var enabled by remember { mutableStateOf(TelemetryUploadSettings.enabled(ctx)) }
    var hasToken by remember { mutableStateOf(TelemetryUploadSettings.hasToken(ctx)) }
    var repo by remember { mutableStateOf(TelemetryUploadSettings.repo(ctx)) }
    var tokenInput by remember { mutableStateOf("") }
    var message by remember { mutableStateOf(TelemetryUploadSettings.lastResult(ctx)) }
    ToggleRow(host, "telemetry-upload", stringResource(R.string.setup_telemetry_upload),
        stringResource(R.string.setup_telemetry_upload_hint), enabled) {
        TelemetryUploadSettings.setEnabled(ctx, it)
        enabled = it
        if (it) com.droiddeck.launcher.telemetry.TelemetryUploader.settingsChanged(ctx)
    }
    if (!enabled) return
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            repo, { repo = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.setup_telemetry_repo)) },
            isError = !TelemetryUploadSettings.validRepo(repo.trim()),
        )
        OutlinedTextField(
            tokenInput, { tokenInput = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(if (hasToken) R.string.setup_telemetry_token_saved else R.string.setup_telemetry_token)) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton(stringResource(R.string.setup_telemetry_save), compact = true, modifier = Modifier.weight(1f)) {
                val repoOk = TelemetryUploadSettings.setRepo(ctx, repo)
                val tokenOk = tokenInput.isBlank() || TelemetryUploadSettings.setToken(ctx, tokenInput)
                tokenInput = ""
                hasToken = TelemetryUploadSettings.hasToken(ctx)
                message = ctx.getString(if (repoOk && tokenOk) R.string.setup_telemetry_saved else R.string.setup_telemetry_invalid)
                if (repoOk && tokenOk) com.droiddeck.launcher.telemetry.TelemetryUploader.settingsChanged(ctx)
            }
            SecondaryButton(stringResource(R.string.setup_telemetry_forget), enabled = hasToken, compact = true, modifier = Modifier.weight(1f)) {
                TelemetryUploadSettings.clearToken(ctx)
                hasToken = false
                message = null
            }
        }
        message?.let { Text(it, fontSize = 12.sp, color = colors.onSurfaceVariant) }
    }
    var testMessage by remember { mutableStateOf<String?>(null) }
    ActionRow(stringResource(R.string.autotest_run_now), testMessage ?: stringResource(R.string.autotest_run_now_hint),
        stringResource(R.string.autotest_run_now_button), onClick = {
            testMessage = ctx.getString(R.string.autotest_checking)
            com.droiddeck.launcher.session.AutoTest.runNow(ctx) { testMessage = it }
        })
    var kadbInstall by remember { mutableStateOf(com.droiddeck.launcher.update.KadbInstaller.enabled(ctx)) }
    ToggleRow(host, "kadb-install", stringResource(R.string.kadb_install),
        com.droiddeck.launcher.update.KadbInstaller.lastResult(ctx) ?: stringResource(R.string.kadb_install_hint), kadbInstall) {
        com.droiddeck.launcher.update.KadbInstaller.setEnabled(ctx, it)
        kadbInstall = it
    }
}

/** Setup > Diagnostics > Remote control, and "Pair with Claude" (the server transport; see agent/RemotePairing). */
@Composable
internal fun RemoteControlRows(host: MenuHost) {
    val ctx = LocalContext.current.applicationContext
    val pairing = com.droiddeck.launcher.agent.RemotePairing
    var remote by remember { mutableStateOf(com.droiddeck.launcher.agent.AgentRemote.enabled(ctx)) }
    var tick by remember { mutableStateOf(0) }
    ToggleRow(host, "remote-control", stringResource(R.string.remote_control),
        com.droiddeck.launcher.agent.AgentRemote.lastResult(ctx) ?: stringResource(R.string.remote_control_hint), remote) {
        com.droiddeck.launcher.agent.AgentRemote.setEnabled(ctx, it)
        remote = it
    }
    if (!remote) return
    var pip by remember { mutableStateOf(com.droiddeck.launcher.agent.RemotePip.enabled(ctx)) }
    ToggleRow(host, "remote-pip", stringResource(R.string.remote_pip), stringResource(R.string.remote_pip_hint), pip) {
        com.droiddeck.launcher.agent.RemotePip.setEnabled(ctx, it)
        pip = it
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) { kotlinx.coroutines.delay(1_000); tick++ }
    }
    if (tick < 0) return
    val code = pairing.pendingCode(ctx)
    val device = pairing.device(ctx)
    val hint = when {
        code != null -> ctx.getString(R.string.remote_pair_code, code.first,
            ((code.second - System.currentTimeMillis()) / 60_000L + 1).toInt())
        pairing.paired(ctx) -> ctx.getString(R.string.remote_paired, device ?: "")
        else -> pairing.lastError(ctx) ?: ctx.getString(R.string.remote_pair_hint)
    }
    if (pairing.paired(ctx) && code == null) {
        ActionRow(stringResource(R.string.remote_pair), hint, stringResource(R.string.remote_pair_forget),
            onClick = { pairing.forget(ctx); tick++ })
    } else {
        ActionRow(stringResource(R.string.remote_pair), hint, stringResource(R.string.remote_pair_button),
            onClick = { pairing.begin(ctx) { } ; tick++ })
    }
}

/** Setup > Diagnostics > Lab agent (default off): CPU test jobs from Claude's server while the phone is down; see agent/LabAgent. */
@Composable
internal fun LabAgentRows(host: MenuHost) {
    val ctx = LocalContext.current.applicationContext
    val control = com.droiddeck.launcher.agent.LabAgentControl
    var on by remember { mutableStateOf(control.enabled(ctx)) }
    var tick by remember { mutableStateOf(0) }
    if (on) androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) { kotlinx.coroutines.delay(2_000); tick++ }
    }
    val last = if (tick >= 0 && on) control.last(ctx) else null
    ToggleRow(host, "lab-agent", stringResource(R.string.lab_agent),
        last?.let { "Last: $it" } ?: stringResource(R.string.lab_agent_hint), on) {
        control.setEnabled(ctx, it)
        on = it
    }
}
