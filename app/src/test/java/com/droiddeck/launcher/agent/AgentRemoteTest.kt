package com.droiddeck.launcher.agent

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AgentRemoteTest {
    @Test
    fun commandIdsComeFromSafeJsonNamesOnly() {
        assertEquals("20261114-0001", AgentRemote.idFromName("20261114-0001.json"))
        assertNull(AgentRemote.idFromName("../x.json"))
        assertNull(AgentRemote.idFromName("a.jpg"))
        assertNull(AgentRemote.idFromName(".json"))
    }

    @Test
    fun pendingSkipsDoneDirectoriesAndOtherFilesInNameOrder() {
        val listing = JSONArray("""[
            {"name": "b.json", "type": "file", "sha": "2"},
            {"name": "a.json", "type": "file", "sha": "1"},
            {"name": "done.json", "type": "file", "sha": "3"},
            {"name": "sub.json", "type": "dir", "sha": "4"},
            {"name": "note.txt", "type": "file", "sha": "5"}]""")
        assertEquals(listOf("a" to "1", "b" to "2"), AgentRemote.pending(listing, setOf("done")))
    }

    private val pair = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val pub = Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP)

    private fun seal(payload: String, key: java.security.PrivateKey = pair.private): JSONObject {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val sig = java.security.Signature.getInstance("SHA256withECDSA").run { initSign(key); update(bytes); sign() }
        return JSONObject().put("payload", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .put("sig", Base64.encodeToString(sig, Base64.NO_WRAP))
    }

    @Test
    fun onlySignedFreshCommandsForThisFileOpen() {
        val good = """{"id": "c1", "expires": 2000, "method": "state"}"""
        val (command, refused) = AgentRemote.unseal(seal(good), "c1", 1000, pub)
        assertNull(refused)
        assertNotNull(command)
        assertEquals("state", command!!.optString("method"))
        assertEquals("id does not match the file name", AgentRemote.unseal(seal(good), "c2", 1000, pub).second)
        assertEquals("expired", AgentRemote.unseal(seal(good), "c1", 3000, pub).second)
        val other = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        assertEquals("bad signature", AgentRemote.unseal(seal(good, other.private), "c1", 1000, pub).second)
        val tampered = seal(good).put("payload", Base64.encodeToString(
            """{"id": "c1", "expires": 2000, "method": "guest"}""".toByteArray(), Base64.NO_WRAP))
        assertEquals("bad signature", AgentRemote.unseal(tampered, "c1", 1000, pub).second)
        assertEquals("no signature", AgentRemote.unseal(JSONObject().put("payload", "e30="), "c1", 1000, pub).second)
    }

    @Test
    fun remoteStartAsksTheSessionToShowOverTheLockScreen() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val run = AgentRemote::class.java.getDeclaredMethod("startSession", android.content.Context::class.java,
            JSONObject::class.java, Boolean::class.javaPrimitiveType)
        run.isAccessible = true
        run.invoke(AgentRemote, app, JSONObject().put("appId", 2868840), false)
        val started = org.robolectric.Shadows.shadowOf(app).nextStartedActivity
        assertEquals(com.droiddeck.launcher.session.SessionService.ACTION_AGENT_START, started.action)
        org.junit.Assert.assertTrue(started.getBooleanExtra(com.droiddeck.launcher.session.SessionService.EXTRA_REMOTE, false))
        org.junit.Assert.assertFalse(started.getBooleanExtra(AgentRemote.EXTRA_PIP, true))
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [34])
    fun smallWindowStartOpensTheSessionInPictureInPicture() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        com.droiddeck.launcher.session.SessionState.pipActive = true // the screen floats at once here
        val run = AgentRemote::class.java.getDeclaredMethod("startSession", android.content.Context::class.java,
            JSONObject::class.java, Boolean::class.javaPrimitiveType)
        run.isAccessible = true
        val result = run.invoke(AgentRemote, app, JSONObject().put("appId", 2868840), true) as JSONObject
        com.droiddeck.launcher.session.SessionState.pipActive = false
        val started = org.robolectric.Shadows.shadowOf(app).nextStartedActivity
        assertEquals(com.droiddeck.launcher.session.SessionService.ACTION_AGENT_START, started.action)
        org.junit.Assert.assertTrue(started.getBooleanExtra(AgentRemote.EXTRA_PIP, false))
        org.junit.Assert.assertTrue(result.optBoolean("pip"))
        org.junit.Assert.assertTrue(RemotePip.enabled(app)) // default on (Cedar)
    }

    @Test
    fun wakeWithoutASessionDoesNothing() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        com.droiddeck.launcher.session.SessionState.running = false
        val wake = AgentRemote::class.java.getDeclaredMethod("wake", android.content.Context::class.java)
        wake.isAccessible = true
        val result = wake.invoke(AgentRemote, app) as JSONObject
        assertEquals(false, result.optBoolean("ok"))
        assertNull(org.robolectric.Shadows.shadowOf(app).nextStartedActivity)
    }

    @Test
    fun shippedKeyIsTheRotatedP256Key() {
        val key = java.security.KeyFactory.getInstance("EC")
            .generatePublic(java.security.spec.X509EncodedKeySpec(Base64.decode(AgentRemote.PUBLIC_KEY, Base64.DEFAULT)))
        assertEquals("EC", key.algorithm)
        assertEquals(false, AgentRemote.PUBLIC_KEY.startsWith("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEC+g8"))
    }

    @Test
    fun handleRefusesUnsignedAndRepeatedCommands() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val bad = AgentRemote.handle(app, "x1", JSONObject().put("payload", "e30=").put("sig", "AAAA")) { _, _ -> true }
        assertEquals("REFUSED", bad.getJSONObject("result").getJSONObject("error").getString("code"))
        val again = AgentRemote.handle(app, "x1", JSONObject()) { _, _ -> true }
        assertEquals("already ran", again.getJSONObject("result").getJSONObject("error").getString("message"))
    }

    @Test
    fun pairingSendsOnlyTheTokenHash() {
        val token = RemotePairing.newToken()
        assertEquals(43, token.length)
        assertEquals(64, RemotePairing.sha256Hex(token).length)
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", RemotePairing.sha256Hex("hello"))
    }
}
