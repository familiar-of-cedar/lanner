package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundIndicatorTest {
    @Test fun shownWhenGameSoundIsOff() {
        assertTrue(SoundIndicator.visible(gameSound = false, volume = 7))
    }

    @Test fun shownWhenVolumeIsZero() {
        assertTrue(SoundIndicator.visible(gameSound = true, volume = 0))
        assertTrue(SoundIndicator.visible(gameSound = false, volume = 0))
    }

    @Test fun hiddenWhenSoundIsOnAndAudible() {
        assertFalse(SoundIndicator.visible(gameSound = true, volume = 1))
    }

    @Test fun silentStreamRaisesToHalfOfMax() {
        assertEquals(7, SoundIndicator.volumeAfterTap(0, 15))
        assertEquals(8, SoundIndicator.volumeAfterTap(0, 16))
    }

    @Test fun tinyMaxStillAudible() {
        assertEquals(1, SoundIndicator.volumeAfterTap(0, 1))
    }

    @Test fun audibleVolumeIsNeverLowered() {
        assertEquals(3, SoundIndicator.volumeAfterTap(3, 15))
        assertEquals(14, SoundIndicator.volumeAfterTap(14, 15))
    }

    @Test fun missingStreamIsLeftAlone() {
        assertEquals(0, SoundIndicator.volumeAfterTap(0, 0))
    }
}
