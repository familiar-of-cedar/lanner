package com.droiddeck.launcher.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.droiddeck.launcher.agent.AgentAccess
import com.droiddeck.launcher.agent.AgentEnv
import com.droiddeck.launcher.agent.AgentException
import com.droiddeck.launcher.agent.AgentPrefs
import com.droiddeck.launcher.agent.AgentRemote
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RemoteSettingsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun call(method: String, request: String) = RemoteSettings.handle(context, method, JSONObject(request))
    private fun code(r: JSONObject) = r.optJSONObject("error")?.optString("code")

    @Test
    fun listCoversEverySettingAndFilters() {
        val r = call("settings.list", "{}")
        assertTrue(r.getBoolean("ok"))
        assertEquals(SettingsRegistry.all.size, r.getJSONArray("settings").length())
        val first = r.getJSONArray("settings").getJSONObject(0)
        for (key in listOf("id", "title", "section", "description", "type", "default", "value", "remote", "applies", "link", "web")) assertTrue(key, first.has(key))
        val found = call("settings.list", """{"query":"microphone"}""").getJSONArray("settings")
        assertEquals("sound.mic", found.getJSONObject(0).getString("id"))
        val inSection = call("settings.list", """{"section":"sound"}""").getJSONArray("settings")
        assertTrue(inSection.length() in 1 until SettingsRegistry.all.size)
        val remoteOnly = call("settings.list", """{"remoteOnly":true}""").getInt("count")
        assertEquals(SettingsRegistry.all.size - 2, remoteOnly)
    }

    @Test
    fun setThenGetRoundTrips() {
        val set = call("settings.set", """{"id":"sound.game_sound","value":true}""")
        assertTrue(set.toString(), set.getBoolean("ok"))
        assertEquals(false, set.get("before"))
        assertEquals(true, set.get("value"))
        assertEquals(true, call("settings.get", """{"id":"sound.game_sound"}""").getJSONObject("setting").get("value"))
        call("settings.set", """{"id":"controls.touch","value":"gestures"}""")
        assertEquals("gestures", call("settings.get", """{"id":"controls.touch"}""").getJSONObject("setting").get("value"))
        call("settings.set", """{"id":"perf.ram_cap_mb","value":"3072"}""")
        assertEquals(3072, call("settings.get", """{"id":"perf.ram_cap_mb"}""").getJSONObject("setting").get("value"))
    }

    @Test
    fun badRequestsAreRefusedAndChangeNothing() {
        assertEquals("UNKNOWN_SETTING", code(call("settings.set", """{"id":"nope","value":1}""")))
        assertEquals("INVALID_VALUE", code(call("settings.set", """{"id":"controls.touch","value":"sideways"}""")))
        assertEquals("INVALID_VALUE", code(call("settings.set", """{"id":"sound.game_sound","value":"maybe"}""")))
        assertEquals("INVALID_REQUEST", code(call("settings.set", """{"id":"sound.game_sound"}""")))
        assertEquals("UNKNOWN_SETTING", code(call("settings.get", """{"id":"x"}""")))
    }

    @Test
    fun theRemoteControlSwitchAndPairingCannotBeSetRemotely() {
        for (id in SettingsRegistry.PHONE_ONLY_IDS) {
            val r = call("settings.set", """{"id":"$id","value":true}""")
            assertFalse(r.getBoolean("ok"))
            assertEquals("PHONE_ONLY", code(r))
        }
        assertFalse(AgentRemote.enabled(context))
        // Even a setting that claims to be remote cannot touch them: the id list is checked on its own.
        assertTrue(SettingsRegistry.PHONE_ONLY_IDS.all { SettingsRegistry.find(it)!!.phoneOnly != null })
        // get and list still show them, flagged.
        val got = call("settings.get", """{"id":"${SettingsRegistry.REMOTE_CONTROL}"}""").getJSONObject("setting")
        assertFalse(got.getBoolean("remote"))
        assertTrue(got.getString("phoneOnlyReason").isNotBlank())
    }

    @Test
    fun theBridgeCannotReachTheKillSwitchEither() {
        AgentAccess.setCommandsEnabled(context, true)
        for (file in listOf("agent", "agent_remote", "agent_remote_pair")) {
            try {
                AgentPrefs.set(context, file, "enabled", "bool", "true")
                fail("$file writable")
            } catch (e: AgentException) { assertEquals("PROTECTED_PREFS", e.code) }
        }
        try { AgentPrefs.get(context, "agent_remote_pair"); fail("pair prefs readable") } catch (e: AgentException) { assertEquals("PROTECTED_PREFS", e.code) }
        assertFalse(AgentRemote.enabled(context))
        AgentEnv // keep the import honest
    }

    @Test
    fun debuggingToolsCanBeSetRemotelyAndEveryChangeIsLogged() {
        RemoteSettingsLog.file(context).delete()
        val on = call("settings.set", """{"id":"${SettingsRegistry.DEBUGGING_TOOLS}","value":true}""")
        assertTrue(on.toString(), on.getBoolean("ok"))
        assertTrue(AgentAccess.commandsEnabled(context))
        val off = call("settings.set", """{"id":"${SettingsRegistry.DEBUGGING_TOOLS}","value":false}""")
        assertTrue(off.getBoolean("ok"))
        assertFalse(AgentAccess.commandsEnabled(context))
        val lines = RemoteSettingsLog.lines(context)
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].contains("diag.debugging_tools false -> true") && lines[0].contains("guest shell"))
        assertTrue(lines[1], lines[1].contains("true -> false"))
    }

    @Test
    fun secretsNeverLeave() {
        call("settings.set", """{"id":"diag.telemetry_token","value":"ghp_${"a".repeat(36)}"}""")
        val got = call("settings.get", """{"id":"diag.telemetry_token"}""").getJSONObject("setting")
        assertTrue(got.getString("value") in setOf("set", "unset"))
        assertTrue(call("settings.list", "{}").toString().lines().none { it.contains("ghp_") })
    }

    @Test
    fun repliesSayWhenAChangeNeedsMore() {
        val session = call("settings.set", """{"id":"perf.fast_sync","value":false}""")
        assertEquals("next_session", session.getString("applies"))
        assertTrue(session.getString("message").contains("next game session"))
        val dialog = call("settings.set", """{"id":"sound.mic","value":true}""")
        assertEquals("system_dialog", dialog.getString("applies"))
        assertTrue(dialog.getString("message").contains("permission"))
    }

    @Test
    fun everyRemoteSettingAcceptsItsOwnCurrentValue() {
        val skip = setOf("diag.lab_agent", "diag.telemetry_upload", "perf.background_app_limit", "diag.telemetry_token", "look.language")
        for (s in SettingsRegistry.all.filter { it.remote && it.type != SettingType.ACTION && it.id !in skip }) {
            val r = call("settings.set", JSONObject().put("id", s.id).put("value", s.read(context)).toString())
            assertTrue("${s.id}: $r", r.optBoolean("ok"))
        }
    }
}
