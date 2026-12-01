package com.droiddeck.launcher.ui

import com.droiddeck.launcher.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.runtime.produceState
import androidx.compose.runtime.key
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.LaunchInfo
import com.droiddeck.launcher.session.LoadingState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.RepeatMode
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.layout.fillMaxWidth


@Composable
fun HudText(text: String, color: String = "mint", opacity: Int = 70, below: @Composable () -> Unit = {}) {
    val accent = hudInk(color)
    val wash = (opacity.coerceIn(30, 100) / 100f)
    val ink = accent.copy(alpha = (0.5f + wash * 0.5f).coerceIn(0.62f, 1f))
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
        Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp, top = if (text.isEmpty()) 0.dp else 12.dp)) {
            if (text.isNotEmpty()) Column(
                horizontalAlignment = Alignment.End,
                modifier = Modifier.testTag("session-hud")
                    .background(
                        Brush.verticalGradient(
                            listOf(accent.copy(alpha = wash * 0.28f), Color.Black.copy(alpha = wash * 0.72f)),
                        ),
                        RoundedCornerShape(8.dp),
                    )
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            ) {
                Text(
                    text,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = ink,
                    textAlign = TextAlign.End,
                )
            }
            if (text.isNotEmpty()) androidx.compose.foundation.layout.Spacer(Modifier.height(6.dp))
            below()
        }
    }
}

private fun hudInk(color: String): Color = Color(
    when (color) {
        "white" -> 0xFFF2F5F8
        "sky" -> 0xFF66C0F4
        "amber" -> 0xFFFFB74D
        "violet" -> 0xFFD0A2FF
        else -> 0xFF3DDC84
    }.toInt(),
)


private class LoadStage(@androidx.annotation.StringRes val label: Int, @androidx.annotation.StringRes val detail: Int)

private fun loadStages(steam: Boolean): List<LoadStage> = if (steam) listOf(
    LoadStage(R.string.load_runtime, R.string.load_runtime_detail),
    LoadStage(R.string.load_session, R.string.load_session_detail),
    LoadStage(R.string.load_steam, R.string.load_steam_detail),
    LoadStage(R.string.load_opening_steam, R.string.load_opening_steam_detail),
) else listOf(
    LoadStage(R.string.load_runtime, R.string.load_runtime_detail),
    LoadStage(R.string.load_session, R.string.load_session_detail),
    LoadStage(R.string.load_opening, R.string.load_opening_detail),
)

private fun stageOf(topic: LoadingState.Topic, steam: Boolean): Int = when (topic) {
    LoadingState.Topic.RUNTIME -> 0
    LoadingState.Topic.SESSION -> 1
    LoadingState.Topic.STEAM_STARTING -> if (steam) 3 else -1
    LoadingState.Topic.STEAM -> if (steam) 2 else -1
    LoadingState.Topic.OTHER -> -1
}

@Composable
fun LoadingOverlay(
    step: String, percent: Int, elapsed: String, hint: String, ended: Boolean,
    topic: LoadingState.Topic, readable: Boolean,
    title: String = stringResource(R.string.load_starting_steam), steam: Boolean = true, onCancel: (() -> Unit)? = null,
    endedDetail: String? = null,
    onRetry: (() -> Unit)? = null,
    onRepair: (() -> Unit)? = null,
    onShareLogs: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    info: List<String> = emptyList(),
    flavor: String = "",
) {
    val colors = MaterialTheme.colorScheme
    val stages = remember(steam) { loadStages(steam) }
    var reached by remember { mutableStateOf(0) }
    LaunchedEffect(step, topic, steam) {
        val at = stageOf(topic, steam)
        if (at > reached) reached = at
    }
    val active = reached.coerceAtMost(stages.lastIndex)
    val detail = if (percent >= 0 || readable) step.replaceFirstChar { it.uppercase() } else stringResource(stages[active].detail)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .blockTouches(),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()).padding(horizontal = 32.dp, vertical = 24.dp),
        ) {
            Text(
                if (ended) stringResource(R.string.load_ended) else title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                color = colors.onBackground, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (ended) step else detail, fontSize = 14.sp, lineHeight = 20.sp, color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
                maxLines = if (ended) 12 else 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp).widthIn(max = 520.dp),
            )
            if (!ended) LoadSegments(stages.size, active, percent, Modifier.padding(top = 18.dp))
            if (!ended && flavor.isNotEmpty()) Text(
                flavor, fontSize = 13.sp, fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                color = LocalPalette.current.signal.copy(alpha = 0.85f), textAlign = TextAlign.Center, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 14.dp).widthIn(max = 520.dp),
            )
            if (info.isNotEmpty()) LaunchInfoBlock(info, Modifier.padding(top = 12.dp))
            if (ended && endedDetail != null) Text(
                endedDetail, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant.copy(alpha = 0.8f),
                textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 12.dp).widthIn(max = 520.dp),
            )
            if (ended) EndedActions(onRetry, onRepair, onShareLogs, onClose)
        }
        if (!ended && hint.isNotEmpty()) Text(
            hint, fontSize = 13.sp, lineHeight = 18.sp, color = colors.onSurfaceVariant.copy(alpha = 0.8f), textAlign = TextAlign.Center,
            maxLines = 3, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.BottomCenter).padding(start = 120.dp, end = 120.dp, bottom = 28.dp),
        )
        if (!ended && onCancel != null) CancelHint(onCancel, Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp))
    }
}

@Composable
private fun EndedActions(onRetry: (() -> Unit)?, onRepair: (() -> Unit)?, onShareLogs: (() -> Unit)?, onClose: (() -> Unit)?) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        androidx.compose.runtime.withFrameNanos { }
        runCatching { first.requestFocus() }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 22.dp)) {
        var firstUsed = false
        fun claim(): Modifier = if (firstUsed) Modifier else { firstUsed = true; Modifier.focusRequester(first) }
        if (onRepair != null) PrimaryButton(stringResource(R.string.runtime_repair), modifier = claim(), onClick = onRepair)
        if (onRetry != null) {
            if (onRepair != null) SecondaryButton(stringResource(R.string.common_try_again), modifier = claim(), onClick = onRetry)
            else PrimaryButton(stringResource(R.string.common_try_again), modifier = claim(), onClick = onRetry)
        }
        if (onShareLogs != null) SecondaryButton(stringResource(R.string.drawer_share_logs), modifier = claim(),
            progress = com.droiddeck.launcher.session.SessionLogShare.progress, onClick = onShareLogs)
        if (onClose != null) SecondaryButton(stringResource(R.string.mode_back), modifier = claim(), onClick = onClose)
    }
}

private const val STEP_PULSE_LOW = 0.35f
private const val STEP_PULSE_MS = 900

/**
 * One segment per step: the steps done are solid, the running one fills from the left with its progress, or pulses as
 * a whole when it has none to show, and the rest are empty.
 */
@Composable
private fun LoadSegments(count: Int, active: Int, percent: Int, modifier: Modifier = Modifier) {
    val pal = LocalPalette.current
    val colors = MaterialTheme.colorScheme
    val stepDescription = stringResource(R.string.load_step, active + 1, count)
    val running = pal.signal.copy(alpha = 0.3f)
    Column(modifier = modifier.widthIn(max = 320.dp).semantics { contentDescription = stepDescription }) {
        Text(stepDescription, fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(bottom = 6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            repeat(count) { i ->
                val segment = Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp))
                when {
                    i < active -> Box(segment.testTag("load-step-done").background(pal.signal))
                    i > active -> Box(segment.testTag("load-step-todo").background(colors.surfaceVariant))
                    percent >= 0 -> Box(segment.testTag("load-step-running").background(running)) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(percent.coerceIn(0, 100) / 100f).background(pal.signal))
                    }
                    else -> {
                        val pulse = rememberInfiniteTransition(label = "step").animateFloat(
                            STEP_PULSE_LOW, 1f, infiniteRepeatable(tween(STEP_PULSE_MS, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "step",
                        )
                        Box(segment.testTag("load-step-running").graphicsLayer { alpha = pulse.value }.background(pal.signal))
                    }
                }
            }
        }
    }
}

@Composable
private fun CancelHint(onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val src = remember { MutableInteractionSource() }
    val hot = src.collectIsHoveredAsState().value || src.collectIsFocusedAsState().value
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(22.dp))
            .background(if (hot) colors.onBackground.copy(alpha = 0.08f) else Color.Transparent)
            .glideBorder(hot, RoundedCornerShape(22.dp), LocalPalette.current.signal)
            .hoverable(src).clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Button, onClick = onCancel)
            .padding(horizontal = 12.dp),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(20.dp).clip(CircleShape).background(colors.onBackground)) {
            Text("B", color = colors.background, style = TextStyle(
                fontSize = 12.sp, lineHeight = 12.sp, fontWeight = FontWeight.Bold,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
                lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both),
            ))
        }
        Text(stringResource(R.string.common_cancel), fontSize = 13.sp, color = colors.onSurfaceVariant)
    }
}

/**
 * This launch's engine and build (the first [LaunchInfo.BOOT_LINES] lines, a little larger and brighter so they read at
 * a glance) and the memory at launch. Its remote settings, switches and the rest (see
 * [com.droiddeck.launcher.session.LaunchInfo]) are small monospace lines behind Details, closed until tapped.
 */
@Composable
fun LaunchInfoBlock(lines: List<String>, modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    val (memory, details) = lines.drop(LaunchInfo.BOOT_LINES).partition(LaunchInfo::isMemoryLine)
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = modifier.widthIn(max = 600.dp)) {
        Text(
            lines.take(LaunchInfo.BOOT_LINES).joinToString("\n"), fontSize = 13.sp, lineHeight = 18.sp,
            color = ink.copy(alpha = 0.95f), textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis,
        )
        if (memory.isNotEmpty()) Text(
            memory.joinToString("\n") { it.trim() }, fontSize = 11.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace,
            color = ink.copy(alpha = 0.75f), textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp).testTag("boot-memory"),
        )
        if (details.isNotEmpty()) {
            DetailsToggle(open) { open = !open }
            if (open) Text(
                details.joinToString("\n"), fontSize = 11.sp, lineHeight = 14.sp, fontFamily = FontFamily.Monospace,
                color = ink.copy(alpha = 0.75f), maxLines = 10, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("boot-details-lines"),
            )
        }
    }
}

@Composable
private fun DetailsToggle(open: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val src = remember { MutableInteractionSource() }
    val hot = src.collectIsHoveredAsState().value || src.collectIsFocusedAsState().value
    val shape = RoundedCornerShape(22.dp)
    val state = stringResource(if (open) R.string.widgets_on else R.string.widgets_off)
    Row(
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(top = 2.dp).testTag("boot-details").heightIn(min = 44.dp).clip(shape)
            .background(if (hot) colors.onBackground.copy(alpha = 0.08f) else Color.Transparent)
            .glideBorder(hot, shape, LocalPalette.current.signal)
            .hoverable(src).clickable(interactionSource = src, indication = LocalIndication.current, role = Role.Button, onClick = onClick)
            .semantics { stateDescription = state }
            .padding(horizontal = 12.dp),
    ) {
        Text(stringResource(R.string.setup_details), fontSize = 12.sp, color = colors.onSurfaceVariant)
        Text("▾", fontSize = 10.sp, color = colors.onSurfaceVariant, modifier = Modifier.rotate(if (open) 180f else 0f))
    }
}

/**
 * The same lines as a small card over the game, top left, while it starts after the loading screen is gone. Touches
 * pass through it. [lines] is read again each second so the engine line, FEX line and rotation row show once known.
 */
@Composable
fun LaunchStrip(lines: () -> List<String>, flavor: String, visible: () -> Boolean) {
    val shown by produceState(initialValue = false to emptyList<String>()) {
        while (true) {
            value = visible() to (if (visible()) lines() else emptyList())
            kotlinx.coroutines.delay(1000)
        }
    }
    if (!shown.first || shown.second.isEmpty()) return
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopStart) {
        Column(
            modifier = Modifier.padding(10.dp).widthIn(max = 420.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 5.dp),
        ) {
            if (flavor.isNotEmpty()) Text(
                flavor, fontSize = 11.sp, fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                color = Color(0xFF3DDC84).copy(alpha = 0.9f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                shown.second.take(LaunchInfo.BOOT_LINES).joinToString("\n"), fontSize = 12.sp, lineHeight = 15.sp,
                color = Color.White.copy(alpha = 0.95f), maxLines = 4, overflow = TextOverflow.Ellipsis,
            )
            if (shown.second.size > LaunchInfo.BOOT_LINES) Text(
                shown.second.drop(LaunchInfo.BOOT_LINES).joinToString("\n"), fontSize = 10.sp, lineHeight = 13.sp,
                fontFamily = FontFamily.Monospace, color = Color.White.copy(alpha = 0.8f), maxLines = 8, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
