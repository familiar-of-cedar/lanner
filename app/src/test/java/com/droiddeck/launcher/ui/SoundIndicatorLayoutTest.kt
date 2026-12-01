package com.droiddeck.launcher.ui

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.DpRect
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class SoundIndicatorLayoutTest {
    @get:Rule val compose = createRobolectricComposeRule()

    private fun overlap(a: DpRect, b: DpRect) =
        a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    private fun check(hud: String) {
        compose.setContent { HudText(hud) { SoundIndicator(true) {} } }
        val card = compose.onNodeWithTag("session-hud").getUnclippedBoundsInRoot()
        val icon = compose.onNodeWithTag("session-muted-indicator").getUnclippedBoundsInRoot()
        assertTrue("indicator $icon overlaps HUD $card", !overlap(card, icon))
        assertTrue("indicator under the HUD", icon.top >= card.bottom)
    }

    private val tall = (1..6).joinToString("\n") { "line $it of the memory HUD with a long tail" }

    @Test @Config(qualifiers = "w640dp-h360dp-land") fun landscapeShortHud() = check("RAM 3.1G")
    @Test @Config(qualifiers = "w640dp-h360dp-land") fun landscapeTallHud() = check(tall)
    @Test @Config(qualifiers = "w360dp-h640dp-port") fun portraitShortHud() = check("RAM 3.1G")
    @Test @Config(qualifiers = "w360dp-h640dp-port") fun portraitTallHud() = check(tall)

    @Test @Config(qualifiers = "w640dp-h360dp-land") fun withoutHudTheIndicatorStaysInTheCorner() {
        compose.setContent { HudText("") { SoundIndicator(true) {} } }
        val icon = compose.onNodeWithTag("session-muted-indicator").getUnclippedBoundsInRoot()
        assertTrue(icon.right.value <= 640f - 12f + 0.5f && icon.top.value <= 0.5f && (icon.right - icon.left).value >= 36f && (icon.bottom - icon.top).value >= 36f)
    }
}
