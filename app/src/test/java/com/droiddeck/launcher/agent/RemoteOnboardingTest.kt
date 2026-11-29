package com.droiddeck.launcher.agent

import com.droiddeck.launcher.agent.RemoteOnboarding.Plan
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteOnboardingTest {
    @Test
    fun ownerDeviceWithNoChoiceTurnsOnWithoutAsking() {
        assertEquals(Plan.OWNER, RemoteOnboarding.plan(saved = null, madeChoiceBefore = false, owner = true))
    }

    @Test
    fun strangerWithNoChoiceIsAsked() {
        assertEquals(Plan.ASK, RemoteOnboarding.plan(saved = null, madeChoiceBefore = false, owner = false))
    }

    @Test
    fun aSavedChoiceIsNeverRevisited() {
        for (saved in listOf("owner", "accepted", "declined", "kept")) {
            assertEquals(Plan.NONE, RemoteOnboarding.plan(saved, madeChoiceBefore = false, owner = true))
            assertEquals(Plan.NONE, RemoteOnboarding.plan(saved, madeChoiceBefore = false, owner = false))
        }
    }

    @Test
    fun aSwitchSetBeforeThisVersionStands() {
        // Cedar turned remote control off (or on) before the default changed: the owner path must not undo it.
        assertEquals(Plan.NONE, RemoteOnboarding.plan(saved = null, madeChoiceBefore = true, owner = true))
        assertEquals(Plan.NONE, RemoteOnboarding.plan(saved = null, madeChoiceBefore = true, owner = false))
    }
}
