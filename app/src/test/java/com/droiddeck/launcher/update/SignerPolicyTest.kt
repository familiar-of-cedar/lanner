package com.droiddeck.launcher.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignerPolicyTest {
    private val test = SignerPolicy.TESTKEY_SHA256
    private val release = "b".repeat(64)
    private val other = "c".repeat(64)

    private fun refusal(
        installed: Set<String>, candidate: Set<String>, history: List<String> = candidate.toList(),
        pin: String = release, lab: Boolean = false,
    ) = SignerPolicy.refusal(installed, candidate, history, pin, lab)

    @Test
    fun theTestKeyDigestIsTheAospOne() {
        assertEquals("a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc", test)
    }

    @Test
    fun digestIsLowercaseHexSha256() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", SignerPolicy.sha256Hex("abc".toByteArray()))
    }

    @Test
    fun aReleaseInstallNeverTakesATestKeyBuild() {
        assertNotNull(refusal(setOf(release), setOf(test)))
        assertTrue(refusal(setOf(release), setOf(test))!!.contains("public test key"))
        // Not even with no key pinned in this build, and not as one of several signers.
        assertNotNull(refusal(setOf(release), setOf(test), pin = ""))
        assertNotNull(refusal(setOf(release), setOf(test, release)))
        assertNotNull(refusal(setOf(other), setOf(test), pin = "", lab = true))
    }

    @Test
    fun aReleaseInstallTakesTheSameKey() {
        assertNull(refusal(setOf(release), setOf(release)))
    }

    @Test
    fun aReleaseInstallRefusesAnyOtherKey() {
        assertNotNull(refusal(setOf(release), setOf(other)))
        assertNotNull(refusal(setOf(release), setOf(release, other)))
    }

    @Test
    fun withNoKeyPinnedTheOldSameSignerRuleHolds() {
        assertNull(refusal(setOf(test), setOf(test), pin = ""))
        assertNull(refusal(setOf(other), setOf(other), pin = ""))
        assertNotNull(refusal(setOf(test), setOf(other), pin = ""))
        assertNotNull(refusal(setOf(test), setOf(release), history = listOf(test, release), pin = ""))
    }

    @Test
    fun withAKeyPinnedATestKeyBuildIsNotTakenByATestKeyInstall() {
        assertNotNull(refusal(setOf(test), setOf(test)))
        assertTrue(refusal(setOf(test), setOf(test))!!.contains("not the release key"))
    }

    @Test
    fun theHandOverIsTakenOnlyWhenThePinnedKeySignsAndItsLineageNamesTheInstall() {
        assertNull(refusal(setOf(test), setOf(release), history = listOf(test, release)))
        // The pinned key alone, with no lineage back to the install, is a different app to Android: refused here too.
        assertNotNull(refusal(setOf(test), setOf(release), history = listOf(release)))
        // A lineage from the test key to somebody else's key is not the pinned one.
        assertNotNull(refusal(setOf(test), setOf(other), history = listOf(test, other)))
        // The lineage must end in the pinned key even when it mentions it.
        assertNotNull(refusal(setOf(test), setOf(other), history = listOf(test, release, other)))
    }

    @Test
    fun aLabBuildKeepsItsKeyAndNeverTakesTheHandOver() {
        assertNull(refusal(setOf(test), setOf(test), lab = true))
        assertNotNull(refusal(setOf(test), setOf(release), history = listOf(test, release), lab = true))
        assertNotNull(refusal(setOf(test), setOf(other), lab = true))
    }

    @Test
    fun missingCertificatesAreRefused() {
        assertNotNull(refusal(emptySet(), setOf(release)))
        assertNotNull(refusal(setOf(release), emptySet()))
    }

    @Test
    fun digestsAreComparedWithoutRegardToCase() {
        assertNull(SignerPolicy.refusal(setOf(release.uppercase()), setOf(release), listOf(release), release.uppercase(), false))
    }
}
