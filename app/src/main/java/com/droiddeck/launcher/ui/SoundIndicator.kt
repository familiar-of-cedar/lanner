package com.droiddeck.launcher.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R

/** A 36 dp speaker-off button in [HudText]'s top-end column: flush with the screen top when there is no HUD, under the HUD card otherwise. */
@Composable
fun SoundIndicator(visible: Boolean, onTap: () -> Unit) {
    if (!visible) return
    Box(
        Modifier.size(SOUND_INDICATOR_SIZE).testTag("session-muted-indicator").clickable(onClick = onTap),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(30.dp).clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                .border(1.dp, Color.White.copy(alpha = 0.55f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.VolumeOff, stringResource(R.string.sound_off_indicator), Modifier.size(18.dp), tint = Color.White.copy(alpha = 0.88f))
        }
    }
}

val SOUND_INDICATOR_SIZE = 36.dp
