package com.droiddeck.launcher.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DirectHostSwitchesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun aotModeUnsetIsJitOnlyAndOneAndThreeAreAccepted() {
        assertNull(DirectEngine.aotMode(emptyMap()).mode)
        assertNull(DirectEngine.aotMode(mapOf(DirectEngine.ENV_MONO_AOT_MODE to " ")).mode)
        assertNull(DirectEngine.aotMode(mapOf(DirectEngine.ENV_MONO_AOT_MODE to "0")).mode)
        assertEquals(1, DirectEngine.aotMode(mapOf(DirectEngine.ENV_MONO_AOT_MODE to "1")).mode)
        assertEquals(3, DirectEngine.aotMode(mapOf(DirectEngine.ENV_MONO_AOT_MODE to "3")).mode)
    }

    @Test fun preInitIsOnUnlessSwitchedOff() {
        assertTrue(DirectEngine.preInitProperties(emptyMap()).isEmpty())
        assertTrue(DirectEngine.preInitProperties(mapOf(DirectEngine.ENV_PREINIT to "1")).isEmpty())
        assertTrue(DirectEngine.preInitProperties(mapOf(DirectEngine.ENV_PREINIT to "dry")).isEmpty())
        assertEquals(mapOf("STARTUP_HOOKS" to ""), DirectEngine.preInitProperties(mapOf(DirectEngine.ENV_PREINIT to "0")))
        assertEquals(mapOf("STARTUP_HOOKS" to ""), DirectEngine.preInitProperties(mapOf(DirectEngine.ENV_PREINIT to " Off ")))
    }

    @Test fun hybridAndTheInterpreterModesAreRefused() {
        for (bad in listOf("2", "5", "8", "full", "-1")) {
            try {
                DirectEngine.aotMode(mapOf(DirectEngine.ENV_MONO_AOT_MODE to bad)); fail("$bad accepted")
            } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("hybrid")) }
        }
    }

    @Test fun imagesAreOnlyLinkedWhenAModeWasAskedFor() {
        val dir = tmp.newFolder("aot")
        File(dir, "sts2.dll.so").writeText("x")
        assertNull("JIT only: no images", DirectEngine.aotImages(DirectEngine.AotMode(null), dir))
        assertEquals(dir, DirectEngine.aotImages(DirectEngine.AotMode(1), dir))
        assertEquals(dir, DirectEngine.aotImages(DirectEngine.AotMode(3), dir))
    }

    @Test fun fullAotWithoutImagesIsRefusedButNormalJustRunsOnTheJit() {
        val empty = tmp.newFolder("none")
        assertNull(DirectEngine.aotImages(DirectEngine.AotMode(1), empty))
        try { DirectEngine.aotImages(DirectEngine.AotMode(3), empty); fail() } catch (e: IllegalStateException) { assertTrue(e.message!!.contains("mode 3")) }
    }

    @Test fun censusSwitchTurnsOnMonosAotLogger() {
        val on = DirectEngine.withCensus(mapOf(DirectEngine.ENV_MONO_CENSUS to "1"))
        assertEquals("debug", on["MONO_LOG_LEVEL"]); assertEquals("aot", on["MONO_LOG_MASK"])
        assertTrue(DirectEngine.withCensus(mapOf("A" to "b")).keys == setOf("A"))
    }

    private fun plan(): DirectEngine.Plan.Ready {
        val files = tmp.newFolder("files")
        val game = DirectEngine.Game("2868840", File(files, "g"), File(files, "g/a.pck"), "sts2", File(files, "g/d"))
        return DirectEngine.Plan.Ready(game, DirectEngine.Paths(files, "2868840"), File(files, "u"), null)
    }

    @Test fun environmentPassesTheAotModeAndTheCensusThrough() {
        val env = DirectEngine.environment(plan(), mapOf(DirectEngine.ENV_MONO_AOT_MODE to "1", DirectEngine.ENV_MONO_CENSUS to "1",
            DirectEngine.ENV_MONO_OPTIONS to "--aot-options=x"))
        assertEquals("1", env[DirectEngine.ENV_MONO_AOT_MODE])
        assertEquals("debug", env["MONO_LOG_LEVEL"])
        assertEquals("--aot-options=x", env[DirectEngine.ENV_MONO_OPTIONS])
        assertEquals("1", env["DROIDDECK_DIRECT"])
    }

    @Test fun modsAreDetectedByPresenceOnly() {
        val install = tmp.newFolder("lib/steamapps/common/Slay the Spire 2")
        val user = tmp.newFolder("user")
        val library = File(tmp.root, "lib")
        assertTrue(DirectMods.find(install, user, library, "2868840").isEmpty())
        File(install, "mods").mkdirs()
        assertTrue("an empty folder is not a mod", DirectMods.find(install, user, library, "2868840").isEmpty())
        File(install, "mods/SomeMod").mkdirs()
        assertEquals(listOf(File(install, "mods")), DirectMods.find(install, user, library, "2868840"))
        File(user, "mods").apply { mkdirs() }.resolve("m.dll").writeText("x")
        File(library, "steamapps/workshop/content/2868840/12345").mkdirs()
        assertEquals(3, DirectMods.find(install, user, library, "2868840").size)
        assertTrue(DirectMods.find(install, user, null, "2868840").size == 2)
    }

    @Test fun manifestListsEveryComposedAssemblyWithItsOrigin() {
        val game = tmp.newFolder("game")
        val data = File(game, "data_sts2_windows_x86_64").apply { mkdirs() }
        val pe = DirectManagedTestPe.assembly("x")
        File(data, "sts2.dll").writeBytes(pe)
        File(data, "GodotSharp.dll").writeBytes(DirectManagedTestPe.assembly("game-godotsharp"))
        File(data, "Steamworks.NET.dll").writeBytes(DirectManagedTestPe.assembly("steam_api64"))
        val kit = tmp.newFolder("kit")
        File(kit, "GodotSharp.dll").writeBytes(DirectManagedTestPe.assembly("stock"))
        val linux = File(tmp.newFolder("m"), "Steamworks.NET.dll").apply { writeBytes(DirectManagedTestPe.assembly("steam_api")) }
        val out = File(tmp.root, "out")
        DirectCompose.compose(game, kit, out, managed = listOf(linux to "Steamworks.NET.dll"))
        val text = File(out, DirectCompose.MANIFEST).readText()
        val stock = DirectManaged.sha256(File(kit, "GodotSharp.dll"))
        assertTrue("the stock GodotSharp wins", text.contains("\"name\": \"GodotSharp.dll\", \"sha256\": \"$stock\"") && text.contains("\"source\": \"kit\""))
        assertTrue(text.contains("\"name\": \"Steamworks.NET.dll\"") && text.contains("\"source\": \"override\""))
        assertTrue(text.contains("\"name\": \"sts2.dll\"") && text.contains("\"source\": \"game\""))
        assertEquals(3, Regex("\"name\"").findAll(text).count())
    }
}

/** A minimal PE32+ managed-looking image (same shape DirectManagedTest uses), distinguished by a marker string. */
object DirectManagedTestPe {
    fun assembly(marker: String): ByteArray {
        val data = ByteArray(0x400)
        val b = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        data[0] = 'M'.code.toByte(); data[1] = 'Z'.code.toByte()
        val pe = 0x80
        b.putInt(0x3C, pe); b.putInt(pe, 0x00004550)
        b.putShort(pe + 4, DirectCompose.AMD64.toShort()); b.putShort(pe + 6, 1)
        val optSize = 112 + 16 * 8
        b.putShort(pe + 20, optSize.toShort())
        val opt = pe + 24
        b.putShort(opt, 0x20B)
        b.putInt(opt + 112 + 14 * 8, 0x2000); b.putInt(opt + 112 + 14 * 8 + 4, 72)
        b.putInt(opt + 112 + 3 * 8, 0x2300); b.putInt(opt + 112 + 3 * 8 + 4, 12)
        val sec = opt + optSize
        b.putInt(sec + 8, 0x200); b.putInt(sec + 12, 0x2000); b.putInt(sec + 16, 0x200); b.putInt(sec + 20, 0x200)
        b.putInt(0x200 + 16, 0x1)
        val m = (marker + "\u0000").toByteArray()
        System.arraycopy(m, 0, data, 0x320, m.size)
        return data
    }
}
