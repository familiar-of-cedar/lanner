package com.droiddeck.launcher.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DirectComposeTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A minimal PE32+ image with a CLI header: enough for peInfo, shaped like a managed assembly. */
    internal fun assembly(machine: Int, flags: Int, readyToRun: Boolean = false): ByteArray {
        val data = ByteArray(0x400)
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        data[0] = 'M'.code.toByte(); data[1] = 'Z'.code.toByte()
        val pe = 0x80
        b.putInt(0x3C, pe)
        b.putInt(pe, 0x00004550)
        b.putShort(pe + 4, machine.toShort())
        b.putShort(pe + 6, 1)
        val optSize = 112 + 16 * 8
        b.putShort(pe + 20, optSize.toShort())
        val opt = pe + 24
        b.putShort(opt, 0x20B)
        b.putInt(opt + 112 + 14 * 8, 0x2000); b.putInt(opt + 112 + 14 * 8 + 4, 72)
        b.putInt(opt + 112 + 3 * 8, 0x2300); b.putInt(opt + 112 + 3 * 8 + 4, 12)
        val sec = opt + optSize
        b.putInt(sec + 8, 0x200); b.putInt(sec + 12, 0x2000); b.putInt(sec + 16, 0x200); b.putInt(sec + 20, 0x200)
        val cli = 0x200
        b.putInt(cli + 16, flags)
        if (readyToRun) {
            b.putInt(cli + 64, 0x2100); b.putInt(cli + 68, 16)
            data[0x300] = 'R'.code.toByte(); data[0x301] = 'T'.code.toByte(); data[0x302] = 'R'.code.toByte()
        }
        return data
    }

    @Test fun plainIlForX64IsOnlyRelabelled() {
        val (fixed, note) = DirectCompose.portable(assembly(DirectCompose.AMD64, 0x1))!!
        assertEquals(DirectCompose.ARM64, DirectCompose.peInfo(fixed)!!.machine)
        assertTrue(note.contains("0x8664 -> 0xaa64"))
    }

    @Test fun anyCpuIsLinkedAsItIs() {
        assertNull(DirectCompose.portable(assembly(0x14C, 0x1)))
    }

    @Test fun readyToRunBecomesPlainIl() {
        val (fixed, note) = DirectCompose.portable(assembly(DirectCompose.AMD64, 0x4, readyToRun = true))!!
        val info = DirectCompose.peInfo(fixed)!!
        assertFalse(info.readyToRun)
        assertEquals(0x1, info.flags)
        assertTrue(note.contains("ReadyToRun"))
    }

    @Test(expected = DirectCompose.MixedMode::class) fun mixedModeIsRefused() {
        DirectCompose.portable(assembly(DirectCompose.AMD64, 0x0))
    }

    @Test fun notAnAssembly() {
        assertNull(DirectCompose.peInfo("not a PE file".toByteArray()))
    }

    @Test fun composeTakesTheKitFirstAndOnlyManagedGameFiles() {
        val game = tmp.newFolder("game")
        val data = File(game, "data_sts2_windows_x86_64").apply { mkdirs() }
        File(data, "sts2.dll").writeBytes(assembly(DirectCompose.AMD64, 0x1))
        File(data, "Mod.dll").writeBytes(assembly(0x14C, 0x1))
        File(data, "GodotSharp.dll").writeBytes(assembly(0x14C, 0x1) + byteArrayOf(1))
        File(data, "System.Runtime.dll").writeBytes(assembly(DirectCompose.AMD64, 0x4, readyToRun = true))
        File(data, "steam_api64.dll").writeText("native")
        File(data, "sts2.runtimeconfig.json").writeText(
            """{"runtimeOptions":{"tfm":"net9.0","configProperties":{"System.GC.Concurrent":false,"A.B":"x"}}}""")
        val kit = tmp.newFolder("kit")
        File(kit, "GodotSharp.dll").writeBytes(assembly(0x14C, 0x1))
        File(kit, "System.Runtime.dll").writeBytes(assembly(0x14C, 0x1))
        File(kit, "libmonosgen-2.0.so").writeText("runtime")
        val aot = tmp.newFolder("aot")
        File(aot, "sts2.dll.so").writeText("image")
        File(aot, "Gone.dll.so").writeText("image")
        val shim = File(tmp.newFolder("native"), "libsteam_api64.so").apply { writeText("shim") }
        val out = File(tmp.root, "out")

        val report = DirectCompose.compose(game, kit, out, aot, listOf(shim to shim.name), mapOf("K" to "V"))

        assertEquals("sts2", report.assembly)
        assertEquals(listOf("Mod.dll", "sts2.dll"), report.gameAssemblies)
        assertEquals(setOf("sts2.dll"), report.patched.keys)
        assertEquals(listOf("sts2.dll.so"), report.aotImages)
        assertEquals(File(kit, "GodotSharp.dll").length(), File(out, "GodotSharp.dll").length())
        assertEquals(File(kit, "System.Runtime.dll").readBytes().toList(), File(out, "System.Runtime.dll").readBytes().toList())
        assertFalse(File(out, "steam_api64.dll").exists())
        assertEquals("shim", File(out, "libsteam_api64.so").readText())
        assertFalse(File(out, "Gone.dll.so").exists())
        val props = File(out, "direct.properties").readLines()
        assertTrue("System.GC.Concurrent=false" in props && "A.B=x" in props && "K=V" in props)
        assertFalse(report.reused)
        assertTrue(DirectCompose.compose(game, kit, out, aot, listOf(shim to shim.name), mapOf("K" to "V")).reused)
    }

    @Test fun startupHookNamedOnlyWhenTheKitCarriesThePreInit() {
        val game = tmp.newFolder("game")
        File(game, "data_sts2_windows_x86_64").apply { mkdirs() }.let { File(it, "sts2.dll").writeBytes(assembly(DirectCompose.AMD64, 0x1)) }
        val plain = tmp.newFolder("kit-plain")
        File(plain, "GodotSharp.dll").writeBytes(assembly(0x14C, 0x1))
        val out = File(tmp.root, "out")
        DirectCompose.compose(game, plain, out)
        assertFalse(File(out, "direct.properties").readLines().any { it.startsWith("STARTUP_HOOKS=") })

        val kit = tmp.newFolder("kit-preinit")
        File(kit, "GodotSharp.dll").writeBytes(assembly(0x14C, 0x1))
        File(kit, "${DirectCompose.PREINIT}.dll").writeBytes(assembly(0x14C, 0x1))
        DirectCompose.compose(game, kit, out)
        assertTrue("STARTUP_HOOKS=Lanner.Direct.PreInit" in File(out, "direct.properties").readLines())
        assertTrue(File(out, "Lanner.Direct.PreInit.dll").isFile)

        // an explicit property wins, an empty one turns the hook off
        DirectCompose.compose(game, kit, out, properties = mapOf("STARTUP_HOOKS" to ""))
        assertTrue("STARTUP_HOOKS=" in File(out, "direct.properties").readLines())
    }

    @Test fun noSteamLibraryUnlessOneIsHandedIn() {
        val game = tmp.newFolder("game")
        val data = File(game, "data_sts2_windows_x86_64").apply { mkdirs() }
        File(data, "sts2.dll").writeBytes(assembly(DirectCompose.AMD64, 0x1))
        File(data, "Steamworks.NET.dll").writeBytes(assembly(0x14C, 0x1))
        val kit = tmp.newFolder("kit")
        File(kit, "GodotSharp.dll").writeBytes(assembly(0x14C, 0x1))
        val out = File(tmp.root, "out")
        DirectCompose.compose(game, kit, out)
        assertNotNull(out.list())
        assertTrue(out.list()!!.none { it.contains("steam_api", ignoreCase = true) })
    }

    private fun steamworks(binds: String) = assembly(DirectCompose.AMD64, 0x1) + (binds + "\u0000").toByteArray()

    @Test fun managedOverrideReplacesTheGamesAssemblyAndIsReported() {
        val game = tmp.newFolder("game")
        val data = File(game, "data_sts2_windows_x86_64").apply { mkdirs() }
        File(data, "sts2.dll").writeBytes(assembly(DirectCompose.AMD64, 0x1))
        File(data, "Steamworks.NET.dll").writeBytes(steamworks("steam_api64"))  // the Windows depot's: 8-byte packing
        val kit = tmp.newFolder("kit")
        File(kit, "GodotSharp.dll").writeBytes(assembly(0x14C, 0x1))
        val linux = File(tmp.newFolder("managed"), "Steamworks.NET.dll").apply { writeBytes(steamworks("steam_api")) }
        val shim = File(tmp.newFolder("native"), "libsteam_api.so").apply { writeText("shim") }
        val out = File(tmp.root, "out")

        val plain = DirectCompose.compose(game, kit, File(tmp.root, "plain"), natives = listOf(shim to shim.name))
        assertEquals("steam_api64", DirectCompose.steamBinding(File(tmp.root, "plain/Steamworks.NET.dll")))
        assertTrue(plain.replaced.isEmpty())

        val report = DirectCompose.compose(game, kit, out, natives = listOf(shim to shim.name), managed = listOf(linux to "Steamworks.NET.dll"))
        assertEquals(listOf("Steamworks.NET.dll"), report.replaced)
        assertTrue(report.line().contains("replaced Steamworks.NET.dll"))
        assertTrue("both assemblies are in the folder", report.gameAssemblies.containsAll(listOf("sts2.dll", "Steamworks.NET.dll")))
        assertEquals("the game's own copy is not taken", "steam_api", DirectCompose.steamBinding(File(out, "Steamworks.NET.dll")))
        // the override is an input of the launch folder: changing it rebuilds
        assertTrue(DirectCompose.compose(game, kit, out, natives = listOf(shim to shim.name), managed = listOf(linux to "Steamworks.NET.dll")).reused)
        linux.writeBytes(steamworks("steam_api") + byteArrayOf(1, 2, 3))
        linux.setLastModified(linux.lastModified() + 5000)
        assertFalse(DirectCompose.compose(game, kit, out, natives = listOf(shim to shim.name), managed = listOf(linux to "Steamworks.NET.dll")).reused)
    }

    @Test(expected = IllegalStateException::class) fun managedOverrideForAnAssemblyTheGameLacksIsRefused() {
        val game = tmp.newFolder("game")
        val data = File(game, "data_sts2_windows_x86_64").apply { mkdirs() }
        File(data, "sts2.dll").writeBytes(assembly(DirectCompose.AMD64, 0x1))
        val kit = tmp.newFolder("kit")
        File(kit, "GodotSharp.dll").writeBytes(assembly(0x14C, 0x1))
        val other = File(tmp.newFolder("managed"), "Steamworks.NET.dll").apply { writeBytes(steamworks("steam_api")) }
        DirectCompose.compose(game, kit, File(tmp.root, "out"), managed = listOf(other to "Steamworks.NET.dll"))
    }

    @Test fun steamBindingNamesTheLibraryTheAssemblyAsksFor() {
        fun bind(name: String, vararg tail: String) = File(tmp.root, "$name-${tail.size}.dll").apply { writeBytes(steamworks(tail.firstOrNull() ?: name)) }
        assertEquals("steam_api64", DirectCompose.steamBinding(bind("steam_api64")))
        assertEquals("steam_api", DirectCompose.steamBinding(bind("steam_api")))
        // sdkencryptedappticket64 and the like must not read as a Steam binding
        assertNull(DirectCompose.steamBinding(File(tmp.root, "none.dll").apply { writeBytes(assembly(DirectCompose.AMD64, 0x1)) }))
        assertNull(DirectCompose.steamBinding(File(tmp.root, "missing.dll")))
    }

    @Test fun findsTheGameInALibrary() {
        val library = tmp.newFolder("Steam")
        File(library, "steamapps").mkdirs()
        File(library, "steamapps/appmanifest_2868840.acf").writeText("\"AppState\"\n{\n\t\"appid\"\t\t\"2868840\"\n\t\"installdir\"\t\t\"Slay the Spire 2\"\n}\n")
        val dir = File(library, "steamapps/common/Slay the Spire 2").apply { mkdirs() }
        assertNull(DirectEngine.findGame(library, "2868840"))
        File(dir, "SlayTheSpire2.pck").writeText("pack")
        File(dir, "data_sts2_windows_x86_64").mkdirs()
        val game = DirectEngine.findGame(library, "2868840")!!
        assertEquals("sts2", game.assembly)
        assertEquals(File(dir, "SlayTheSpire2.pck"), game.pack)
        assertNull(DirectEngine.findGame(library, "1"))
    }

    @Test fun userFolderIsTheContainerEnginesOwn() {
        val paths = DirectEngine.Paths(File("/data/user/0/app/files"), DirectEngine.STS2)
        assertEquals(File("/data/user/0/app/files/linuxfs/root/.local/share/SlayTheSpire2"), DirectEngine.userDir(paths, DirectEngine.STS2))
        assertNull(DirectEngine.userDir(paths, "1"))
        assertEquals(mapOf("A" to "1", "B" to "x=y"), DirectEngine.parseEnv("A=1;B=x=y\n=bad;novalue"))
    }
}
