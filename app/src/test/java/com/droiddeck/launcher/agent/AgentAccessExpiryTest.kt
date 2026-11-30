package com.droiddeck.launcher.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAccessExpiryTest {
    private val hour = 60 * 60_000L
    private val t0 = 1_000_000_000L

    @Test
    fun staysOnWithinTheLimitInTheSameBoot() {
        assertFalse(AgentAccess.expired(false, t0, 7, t0 + hour, 7))
        assertFalse(AgentAccess.expired(false, t0, 7, t0 + AgentAccess.MAX_ON_MS - 1, 7))
    }

    @Test
    fun switchesOffAtTheLimit() {
        assertTrue(AgentAccess.expired(false, t0, 7, t0 + AgentAccess.MAX_ON_MS, 7))
        assertTrue(AgentAccess.expired(false, t0, 7, t0 + 30 * hour, 7))
    }

    @Test
    fun switchesOffAtReboot() {
        assertTrue(AgentAccess.expired(false, t0, 7, t0 + 1, 8))
    }

    @Test
    fun aClockThatWentBackwardsExpiresIt() {
        assertTrue(AgentAccess.expired(false, t0, 7, t0 - 1, 7))
    }

    @Test
    fun aLabBuildNeverExpires() {
        assertFalse(AgentAccess.expired(true, t0, 7, t0 + 100 * hour, 9))
    }

    @Test
    fun anUnstampedSwitchGetsItsClockStartedByTheCaller() {
        assertFalse(AgentAccess.expired(false, 0L, 7, t0, 7))
    }
}
