package com.droiddeck.launcher.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class DirectInputFeelTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun theExperimentDecidesUnlessTheLaunchEnvironmentSaysOneOrZero() {
        assertFalse(DirectInputFeel.on(false, emptyMap()))
        assertTrue(DirectInputFeel.on(true, emptyMap()))
        assertTrue(DirectInputFeel.on(false, mapOf(DirectInputFeel.ENV to "1")))
        assertFalse(DirectInputFeel.on(true, mapOf(DirectInputFeel.ENV to " 0 ")))
        assertFalse(DirectInputFeel.on(true, mapOf(DirectInputFeel.ENV to "off")))
        try { DirectInputFeel.on(false, mapOf(DirectInputFeel.ENV to "yes")); fail("a typo must be refused") } catch (_: IllegalArgumentException) {}
    }

    @Test fun offNamesNoHookAndTellsTheAssemblyToDoNothing() {
        assertEquals(emptyList<String>(), DirectInputFeel.hooks(false))
        assertEquals(mapOf(DirectInputFeel.ENV to "0"), DirectInputFeel.environment(false))
        assertEquals(listOf("Lanner.Direct.InputFeel"), DirectInputFeel.hooks(true))
        assertEquals(mapOf(DirectInputFeel.ENV to "1"), DirectInputFeel.environment(true))
    }

    private fun assembly() = DirectComposeTest().assembly(0x14C, 0x1)

    @Test fun theHookIsNamedAfterThePreInitOnlyWhenOnAndOnlyWhenTheKitCarriesIt() {
        val game = tmp.newFolder("game")
        File(game, "data_sts2_windows_x86_64").apply { mkdirs() }.let { File(it, "sts2.dll").writeBytes(DirectComposeTest().assembly(DirectCompose.AMD64, 0x1)) }
        val kit = tmp.newFolder("kit")
        File(kit, "GodotSharp.dll").writeBytes(assembly())
        File(kit, "${DirectCompose.PREINIT}.dll").writeBytes(assembly())
        val out = File(tmp.root, "out")
        fun hooks() = File(out, "direct.properties").readLines().first { it.startsWith("STARTUP_HOOKS=") }

        // on, but the kit of this build has no such assembly: nothing is named
        DirectCompose.compose(game, kit, out, hooks = DirectInputFeel.hooks(true))
        assertEquals("STARTUP_HOOKS=Lanner.Direct.PreInit", hooks())

        File(kit, "${DirectInputFeel.ASSEMBLY}.dll").writeBytes(assembly())
        DirectCompose.compose(game, kit, out, hooks = DirectInputFeel.hooks(false))
        assertEquals("STARTUP_HOOKS=Lanner.Direct.PreInit", hooks())
        assertTrue(File(out, "Lanner.Direct.InputFeel.dll").isFile)

        // switching it on recomposes the folder (the hooks are part of what the folder was made from)
        val on = DirectCompose.compose(game, kit, out, hooks = DirectInputFeel.hooks(true))
        assertFalse(on.reused)
        assertEquals("STARTUP_HOOKS=Lanner.Direct.PreInit:Lanner.Direct.InputFeel", hooks())
        assertTrue(DirectCompose.compose(game, kit, out, hooks = DirectInputFeel.hooks(true)).reused)
        assertFalse(DirectCompose.compose(game, kit, out).reused)
        assertEquals("STARTUP_HOOKS=Lanner.Direct.PreInit", hooks())

        // with the pre-init switched off the buffer is still the only hook
        DirectCompose.compose(game, kit, out, properties = mapOf("STARTUP_HOOKS" to ""), hooks = DirectInputFeel.hooks(true))
        assertEquals("STARTUP_HOOKS=Lanner.Direct.InputFeel", hooks())
    }

    @Test fun onlyTheDropMessageIsUnderstood() {
        val drop = DirectInputFeel.parseDrop("drop 3 the hand changed")!!
        assertEquals(3, drop.presses)
        assertEquals("the hand changed", drop.reason)
        assertEquals("", DirectInputFeel.parseDrop("drop 1")!!.reason)
        assertNull(DirectInputFeel.parseDrop("drop 0 x"))
        assertNull(DirectInputFeel.parseDrop("drop many x"))
        assertNull(DirectInputFeel.parseDrop("press a"))
        assertNull(DirectInputFeel.parseDrop(""))
    }

    @Test fun aBurstThatIsGivenUpBuzzesOnce() {
        val gate = DirectInputFeel.BuzzGate(250)
        assertTrue(gate.allow(1_000))
        assertFalse(gate.allow(1_080))
        assertFalse(gate.allow(1_249))
        assertTrue(gate.allow(1_250))
        assertTrue(gate.allow(-5_000 + 10_000))
    }

    @Test fun theListenerHearsADropOnItsLoopbackPort() {
        val heard = LinkedBlockingQueue<DirectInputFeel.Drop>()
        val listener = DirectInputFeel.Listener { heard.add(it) }
        try {
            listener.start()
            assertTrue(listener.port > 0)
            DatagramSocket().use { s ->
                for (text in listOf("noise", "drop 2 waited too long")) {
                    val bytes = text.toByteArray(Charsets.US_ASCII)
                    s.send(DatagramPacket(bytes, bytes.size, InetAddress.getLoopbackAddress(), listener.port))
                }
            }
            val drop = heard.poll(5, TimeUnit.SECONDS)!!
            assertEquals(2, drop.presses)
            assertEquals("waited too long", drop.reason)
            assertNull(heard.poll(200, TimeUnit.MILLISECONDS))
        } finally {
            listener.close()
        }
    }
}
