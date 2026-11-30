package com.droiddeck.launcher.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DirectManagedTest {
    @get:Rule val tmp = TemporaryFolder()

    /** A minimal x86-64 IL PE like the real Linux Steamworks.NET (machine 0x8664, ILONLY), binding [binds]. */
    private fun assembly(binds: String, extra: Byte = 0): ByteArray {
        val data = ByteArray(0x400)
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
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
        val name = (binds + "\u0000").toByteArray()
        System.arraycopy(name, 0, data, 0x320, name.size)
        data[0x3F0] = extra
        return data
    }

    private val good = assembly("steam_api")
    private val goodSha = DirectManaged.sha256(ByteArrayInputStream(good))
    private val pinned = DirectManaged.Pinned("2024.8.0", goodSha)

    private fun assets(vararg entries: Pair<String, ByteArray>): (String) -> java.io.InputStream {
        val map = entries.toMap()
        return { path -> ByteArrayInputStream(map[path] ?: throw FileNotFoundException(path)) }
    }

    private val licence = "The MIT License (MIT)".toByteArray()
    private fun apk(asset: ByteArray = good) = assets(
        "${DirectManaged.ASSET_DIR}/${DirectManaged.ASSEMBLY}" to asset,
        "${DirectManaged.ASSET_DIR}/${DirectManaged.LICENSE}" to licence)

    @Test fun sha256IsTheStandardOne() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", DirectManaged.sha256(ByteArrayInputStream(ByteArray(0))))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", DirectManaged.sha256(ByteArrayInputStream("abc".toByteArray())))
    }

    @Test fun installCopiesTheAssemblyAndItsLicence() {
        val dir = File(tmp.root, "managed/2868840")
        val file = DirectManaged.install(apk(), dir, pinned)
        assertEquals(File(dir, "Steamworks.NET.dll"), file)
        assertEquals(goodSha, DirectManaged.sha256(file))
        assertEquals("The MIT License (MIT)", File(dir, DirectManaged.LICENSE).readText())
        assertFalse("no temp file is left", File(dir, "Steamworks.NET.dll.part").exists())
    }

    @Test fun installReplacesAStaleFileLeftByHandOrAnOlderBuild() {
        val dir = tmp.newFolder("managed")
        File(dir, "Steamworks.NET.dll").writeBytes(assembly("steam_api64"))
        DirectManaged.install(apk(), dir, pinned)
        assertEquals(goodSha, DirectManaged.sha256(File(dir, "Steamworks.NET.dll")))
    }

    @Test fun installLeavesAFileThatAlreadyMatchesAlone() {
        val dir = tmp.newFolder("managed")
        val f = File(dir, "Steamworks.NET.dll").apply { writeBytes(good); setLastModified(1_000_000L) }
        DirectManaged.install(apk(assembly("steam_api", 9)), dir, pinned)  // a different asset would fail the check if it were copied
        assertEquals(1_000_000L, f.lastModified())
    }

    @Test fun installRefusesAnAssetThatIsNotTheRecordedFileAndLeavesNothingBehind() {
        val dir = tmp.newFolder("managed")
        val e = runCatching { DirectManaged.install(apk(assembly("steam_api", 7)), dir, pinned) }.exceptionOrNull()
        assertTrue(e is DirectManaged.Mismatch)
        assertTrue(e!!.message!!.contains("recorded $goodSha"))
        assertTrue(e.message!!.contains("2024.8.0"))
        assertFalse(File(dir, "Steamworks.NET.dll").exists())
        assertFalse(File(dir, "Steamworks.NET.dll.part").exists())
    }

    @Test fun installRefusesWhenTheApkLacksTheAssemblyOrTheLicenceOrTheBuildRecordsNothing() {
        val dir = tmp.newFolder("managed")
        val none = runCatching { DirectManaged.install(assets(), dir, pinned) }.exceptionOrNull()
        assertTrue(none is DirectManaged.Mismatch && none.message!!.contains("does not carry"))
        val noLicence = runCatching {
            DirectManaged.install(assets("${DirectManaged.ASSET_DIR}/${DirectManaged.ASSEMBLY}" to good), tmp.newFolder("m2"), pinned)
        }.exceptionOrNull()
        assertTrue(noLicence is DirectManaged.Mismatch && noLicence.message!!.contains("licence"))
        val unpinned = runCatching { DirectManaged.install(apk(), tmp.newFolder("m3"), DirectManaged.Pinned("", "")) }.exceptionOrNull()
        assertTrue(unpinned is DirectManaged.Mismatch && unpinned.message!!.contains("sha256"))
    }

    private fun composedFolder(managedDir: File): File {
        val game = tmp.newFolder("game")
        val data = File(game, "data_sts2_windows_x86_64").apply { mkdirs() }
        File(data, "sts2.dll").writeBytes(assembly("x"))
        File(data, "Steamworks.NET.dll").writeBytes(assembly("steam_api64"))  // the depot's Windows build
        val kit = tmp.newFolder("kit")
        File(kit, "GodotSharp.dll").writeBytes(assembly("x"))
        val out = File(tmp.root, "launch")
        DirectCompose.compose(game, kit, out, managed = listOf(File(managedDir, "Steamworks.NET.dll") to "Steamworks.NET.dll"))
        return File(out, "Steamworks.NET.dll")
    }

    @Test fun verifyAcceptsTheComposedPinnedAssemblyAndSeesTheRelabel() {
        val dir = tmp.newFolder("managed")
        DirectManaged.install(apk(), dir, pinned)
        val composed = composedFolder(dir)
        assertNotNull("the composer relabels an x86-64 IL image, so the sha differs from the pin", composed.takeIf { DirectManaged.sha256(it) != goodSha })
        assertNull(DirectManaged.verify(dir, composed, pinned))
        assertEquals("steam_api", DirectCompose.steamBinding(composed))
    }

    @Test fun verifyRefusesAChangedCopyAChangedLaunchFolderAndMissingFiles() {
        val dir = tmp.newFolder("managed")
        DirectManaged.install(apk(), dir, pinned)
        val composed = composedFolder(dir)
        assertNotNull(DirectManaged.verify(dir, File(tmp.root, "nope.dll"), pinned))
        composed.appendBytes(byteArrayOf(1))
        val launch = DirectManaged.verify(dir, composed, pinned)
        assertTrue(launch!!.contains("launch folder"))
        File(dir, "Steamworks.NET.dll").appendBytes(byteArrayOf(1))
        val copy = DirectManaged.verify(dir, composed, pinned)
        assertTrue(copy!!.contains("expected $goodSha"))
        File(dir, "Steamworks.NET.dll").delete()
        assertTrue(DirectManaged.verify(dir, composed, pinned)!!.contains("missing"))
        assertNotNull(DirectManaged.verify(dir, composed, DirectManaged.Pinned("", "")))
    }

    @Test fun theGamesOwnWindowsAssemblyIsRefusedByTheCheckIfTheOverrideDidNotHappen() {
        // Composing without the override leaves the depot's steam_api64 build in the folder: the check must not pass it.
        val dir = tmp.newFolder("managed")
        DirectManaged.install(apk(), dir, pinned)
        val game = tmp.newFolder("game2")
        val data = File(game, "data_sts2_windows_x86_64").apply { mkdirs() }
        File(data, "sts2.dll").writeBytes(assembly("x"))
        File(data, "Steamworks.NET.dll").writeBytes(assembly("steam_api64"))
        val kit = tmp.newFolder("kit2")
        File(kit, "GodotSharp.dll").writeBytes(assembly("x"))
        val out = File(tmp.root, "launch2")
        DirectCompose.compose(game, kit, out)
        assertNotNull(DirectManaged.verify(dir, File(out, "Steamworks.NET.dll"), pinned))
    }
}
