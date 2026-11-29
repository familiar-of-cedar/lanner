package com.droiddeck.launcher.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceFingerprintTest {
    @Test
    fun hashIsSaltedSha256OfTheIdLowercaseHex() {
        // sha256("lanner-device-v1|abc123"), computed independently with sha256sum
        assertEquals("c488b937ae6acd838636834394f8aa621e139e14a4e2452b57cfce2c0cff9804", DeviceFingerprint.hash("abc123"))
    }

    @Test
    fun whitespaceAroundTheIdIsIgnored() {
        assertEquals(DeviceFingerprint.hash("abc123"), DeviceFingerprint.hash("  abc123\n"))
    }

    @Test
    fun noUsableIdGivesNoFingerprint() {
        assertNull(DeviceFingerprint.hash(null))
        assertNull(DeviceFingerprint.hash(""))
        assertNull(DeviceFingerprint.hash("   "))
        assertNull(DeviceFingerprint.hash("9774d56d682e549c"))   // the id some devices share
    }

    @Test
    fun theRawIdNeverAppearsInTheHash() {
        val raw = "0123456789abcdef"
        val fp = DeviceFingerprint.hash(raw)!!
        assertEquals(64, fp.length)
        assertFalse(fp.contains(raw))
        assertFalse(fp.contains(raw.take(8)))
    }

    @Test
    fun differentIdsGiveDifferentHashes() {
        assertFalse(DeviceFingerprint.hash("aaaa1111bbbb2222") == DeviceFingerprint.hash("aaaa1111bbbb2223"))
    }
}
