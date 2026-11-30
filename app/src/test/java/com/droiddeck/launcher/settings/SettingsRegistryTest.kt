package com.droiddeck.launcher.settings

import android.content.Context
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SettingsRegistryTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val all get() = SettingsRegistry.all

    @Test
    fun everySettingHasAStableIdAndCompleteMetadata() {
        val ids = all.map { it.id }
        assertEquals("duplicate ids", ids.size, ids.toSet().size)
        val sections = SettingsRegistry.sections.map { it.id }.toSet()
        for (s in all) {
            assertTrue("bad id ${s.id}", Regex("[a-z0-9][a-z0-9_.-]{0,63}").matches(s.id))
            assertTrue("${s.id} title", s.title.isNotBlank())
            assertTrue("${s.id} description", s.description.isNotBlank())
            assertTrue("${s.id} section ${s.section}", s.section in sections)
            if (s.type == SettingType.CHOICE) assertTrue("${s.id} options", s.options.isNotEmpty())
        }
        assertTrue("registry should cover the app: ${all.size}", all.size > 100)
    }

    @Test
    fun defaultsFitTheirOwnType() {
        for (s in all.filter { it.type != SettingType.ACTION }) {
            assertNotNull("${s.id} default ${s.default} is not a valid value", s.coerce(s.default))
        }
    }

    @Test
    fun onlyTheKillSwitchItsPairingAndTheTwoWideningSwitchesArePhoneOnly() {
        val phoneOnly = all.filter { !it.remote }.map { it.id }.toSet()
        assertEquals(setOf(SettingsRegistry.REMOTE_CONTROL, SettingsRegistry.REMOTE_PAIRING,
            SettingsRegistry.DEBUGGING_TOOLS, SettingsRegistry.KADB_INSTALL), phoneOnly)
        assertEquals(SettingsRegistry.PHONE_ONLY_IDS, phoneOnly)
        all.filter { !it.remote }.forEach { assertTrue(it.phoneOnly!!.isNotBlank()) }
    }

    @Test
    fun everySettingReadsWithoutFailing() {
        for (s in all) s.read(context)
    }

    @Test
    fun searchMatchesTitlesSynonymsAndDescriptions() {
        fun ids(q: String) = SettingsSearch.search(all, q).map { it.id }
        assertEquals("look.theme", ids("theme").first())
        assertTrue("look.scale" in ids("font"))
        assertTrue("sound.mic" in ids("microphone"))
        assertTrue("sound.mic" in ids("voice"))
        assertTrue("downloads.source" in ids("mirror"))
        assertTrue(SettingsRegistry.DEBUGGING_TOOLS in ids("shell"))
        assertTrue(SettingsRegistry.REMOTE_CONTROL in ids("claude remote"))
        assertTrue(ids("zzzqqq").isEmpty())
        assertEquals(all.size, ids("  ").size)
        // Every word has to match.
        assertTrue("look.theme" !in ids("theme microphone"))
    }

    @Test
    fun coerceChecksValues() {
        val bool = SettingsRegistry.find("sound.game_sound")!!
        assertEquals(true, bool.coerce("on"))
        assertEquals(false, bool.coerce(0))
        assertNull(bool.coerce("maybe"))
        val choice = SettingsRegistry.find("controls.touch")!!
        assertEquals("gestures", choice.coerce("gestures"))
        assertNull(choice.coerce("nope"))
        val number = SettingsRegistry.find("perf.ram_cap_mb")!!
        assertEquals(2048, number.coerce(2048))
        assertEquals(2048, number.coerce("2048"))
        assertNull(number.coerce(-1))
        assertNull(number.coerce(1.5))
        val steps = SettingsRegistry.find("controls.back_double_tap_ms")!!
        assertEquals("300", steps.coerce(300))
    }

    @Test
    fun deepLinksNameTheSetting() {
        assertEquals("lanner://settings/look.theme", SettingsLink.app("look.theme"))
        assertEquals("https://apps.comb.chat/lab-api/s/look.theme", SettingsLink.web("look.theme"))
        assertEquals("look.theme", SettingsLink.idOf(android.net.Uri.parse("lanner://settings/look.theme")))
        assertNull(SettingsLink.idOf(android.net.Uri.parse("lanner://other/look.theme")))
        assertNull(SettingsLink.idOf(android.net.Uri.parse("https://evil.example/settings/look.theme")))
        assertNull(SettingsLink.idOf(android.net.Uri.parse("lanner://settings/../x")))
        assertFalse(SettingsLink.idOf(null) != null)
    }
}
