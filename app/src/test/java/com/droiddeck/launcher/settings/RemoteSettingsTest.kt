package com.droiddeck.launcher.settings

import android.content.Context
import org.robolectric.RuntimeEnvironment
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
    private val context: Context get() = RuntimeEnvironment.getApplication()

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
        assertEquals(SettingsRegistry.all.size - SettingsRegistry.PHONE_ONLY_IDS.size, remoteOnly)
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
        for (file in listOf("agent", "agent_remote", "agent_remote_pair", "kadb_install")) {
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
    fun debuggingToolsAndSilentInstallsCannotBeSetRemotelyAndTheAttemptIsLogged() {
        RemoteSettingsLog.file(context).delete()
        for (id in listOf(SettingsRegistry.DEBUGGING_TOOLS, SettingsRegistry.KADB_INSTALL)) {
            val r = call("settings.set", """{"id":"$id","value":true}""")
            assertFalse(r.toString(), r.getBoolean("ok"))
            assertEquals("PHONE_ONLY", code(r))
            assertTrue(r.getJSONObject("error").getString("message").contains("only be changed on the phone"))
            // Neither another value type nor a missing value gets past the refusal.
            assertEquals("PHONE_ONLY", code(call("settings.set", """{"id":"$id","value":"on"}""")))
            assertEquals("PHONE_ONLY", code(call("settings.set", """{"id":"$id"}""")))
        }
        assertFalse(AgentAccess.commandsEnabled(context))
        assertFalse(com.droiddeck.launcher.update.KadbInstaller.enabled(context))
        val lines = RemoteSettingsLog.lines(context)
        assertEquals(6, lines.size)
        assertTrue(lines[0], lines[0].contains("diag.debugging_tools REFUSED") && lines[0].contains("phone only"))
        assertTrue(lines[3], lines[3].contains("diag.kadb_install REFUSED"))
    }

    @Test
    fun theTwoSettingsStillShowAndAreFlaggedPhoneOnly() {
        for (id in listOf(SettingsRegistry.DEBUGGING_TOOLS, SettingsRegistry.KADB_INSTALL)) {
            val got = call("settings.get", """{"id":"$id"}""").getJSONObject("setting")
            assertFalse(got.getBoolean("remote"))
            assertTrue(got.getString("phoneOnlyReason").isNotBlank())
            assertTrue(id in SettingsRegistry.PHONE_ONLY_IDS)
        }
    }

    @Test
    fun theSettingsScreenStillSwitchesThemLocally() {
        // The phone's own screen calls the setting's write; that path is unchanged and is the only way on.
        val debugging = SettingsRegistry.find(SettingsRegistry.DEBUGGING_TOOLS)!!
        assertEquals(null, debugging.write(context, true))
        assertTrue(AgentAccess.commandsEnabled(context))
        AgentAccess.requireCommands(context)
        // and a command that needs them works while they are on, e.g. reading a preference file through the bridge
        assertTrue(AgentPrefs.get(context, "agent_remote").has("values"))
        assertEquals(null, debugging.write(context, false))
        assertFalse(AgentAccess.commandsEnabled(context))
        val kadb = SettingsRegistry.find(SettingsRegistry.KADB_INSTALL)!!
        assertEquals(null, kadb.write(context, true))
        assertTrue(com.droiddeck.launcher.update.KadbInstaller.enabled(context))
        assertEquals(null, kadb.write(context, false))
        assertFalse(com.droiddeck.launcher.update.KadbInstaller.enabled(context))
    }

    @Test
    fun withDebuggingToolsOnTheBridgeStillCannotWriteTheSilentInstallSwitch() {
        AgentAccess.setCommandsEnabled(context, true)
        try {
            AgentPrefs.set(context, "kadb_install", "enabled", "bool", "true")
            fail("kadb_install writable")
        } catch (e: AgentException) { assertEquals("PROTECTED_PREFS", e.code) }
        assertFalse(com.droiddeck.launcher.update.KadbInstaller.enabled(context))
        AgentAccess.setCommandsEnabled(context, false)
    }

    @Test
    fun theUiToolRefusesTheSwitchesTags() {
        for (tag in listOf("setting-agent-commands", "setting-diag.debugging_tools", "registry-diag.debugging_tools",
            "setting-diag.kadb_install", "setting-kadb-install", "setting-remote-control", "setting-diag.remote_control")) {
            assertTrue(tag, tag in com.droiddeck.launcher.agent.AgentUi.GATED_TAGS)
        }
        assertFalse("setting-sound.mic" in com.droiddeck.launcher.agent.AgentUi.GATED_TAGS)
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
