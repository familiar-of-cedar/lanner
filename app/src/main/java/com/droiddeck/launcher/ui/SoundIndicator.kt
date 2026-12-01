package com.droiddeck.launcher.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.R

/** A 36 dp quiet speaker-off button in the top-end corner, where the pad's quick toggle (bottom-start) and the launch strip (top-start) are not. */
@Composable
fun SoundIndicator(visible: Boolean, onTap: () -> Unit) {
    if (!visible) return
    Box(Modifier.fillMaxSize().exposeTestTags(), contentAlignment = Alignment.TopEnd) {
        Box(
            Modifier.padding(top = 48.dp, end = 12.dp).size(36.dp).alpha(0.4f)
                .testTag("session-muted-indicator").clickable(onClick = onTap),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.VolumeOff, stringResource(R.string.sound_off_indicator), Modifier.size(20.dp))
        }
    }
}
