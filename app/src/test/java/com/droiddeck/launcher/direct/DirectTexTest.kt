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

class DirectTexTest {
    @get:Rule val tmp = TemporaryFolder()

    // tools/direct/tex/direct_texpack.py write_pack([("res://a.ctex", b"GST2abcd"), ("res://project.godot", b"x")]); its `key` is KEY
    // (tools/direct/tex/tests/test_texpack.py holds the same pair).
    private val packHex = "4744504303000000040000000500000001000000020000000000000000000000800000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000475354326162636478000000000000000000000000000000020000000c0000007265733a2f2f612e63746578680000000000000008000000000000004c84557498817bfc3964530eadedb64600000000140000007265733a2f2f70726f6a6563742e676f646f7400700000000000000001000000000000009dd4e461268c8034f5c8564e155c67a600000000"
    private val key = "811c11507c2dd4e0"

    private fun pack(): File = File(tmp.newFolder(), "game.pck").apply { writeBytes(packHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()) }

    @Test fun keyIsTheDesktopToolsKey() {
        assertEquals(key, DirectTex.packKey(pack()))
    }

    @Test fun keyChangesWithAnyDirectoryByteAndIsNullForOtherFiles() {
        val p = pack()
        val bytes = p.readBytes()
        bytes[bytes.size - 5] = (bytes[bytes.size - 5] + 1).toByte()
        p.writeBytes(bytes)
        assertFalse(key == DirectTex.packKey(p))
        p.writeText("not a pack at all, but longer than forty bytes of text")
        assertNull(DirectTex.packKey(p))
        assertNull(DirectTex.packKey(File(p.parentFile, "missing.pck")))
    }

    @Test fun aMatchingOverlayIsMountedAndAnotherVersionsIsNot() {
        val p = pack()
        val dir = tmp.newFolder("tex")
        val none = DirectTex.choose(p, dir, emptyMap())
        assertTrue(none.env.isEmpty())
        assertTrue(none.line, none.line.contains("no ASTC overlay for pack key $key"))
        File(dir, "astc-0000000000000000.pck").writeBytes(ByteArray(200))
        val stale = DirectTex.choose(p, dir, emptyMap())
        assertTrue(stale.env.isEmpty())
        assertTrue(stale.line, stale.line.contains("built from another version of the game"))
        val overlay = File(dir, "astc-$key.pck").apply { writeBytes(ByteArray(200)) }
        val on = DirectTex.choose(p, dir, mapOf(DirectTex.ENV_MODE to "auto"))
        assertEquals(mapOf(DirectTex.ENV_OVERLAYS to overlay.absolutePath), on.env)
        assertTrue(DirectTex.choose(p, dir, mapOf(DirectTex.ENV_MODE to "off")).env.isEmpty())
        try { DirectTex.choose(p, dir, mapOf(DirectTex.ENV_MODE to "astc6")); fail("a typo must be refused") } catch (_: IllegalArgumentException) {}
    }

    @Test fun aTruncatedOverlayIsNotMounted() {
        val p = pack()
        val dir = tmp.newFolder("tex")
        File(dir, "astc-$key.pck").writeBytes(ByteArray(40))
        assertTrue(DirectTex.choose(p, dir, emptyMap()).env.isEmpty())
    }

    @Test fun diagnosticsAndTheRenderCacheFolderAreDefaultsThatDirectEnvOverrides() {
        val files = tmp.newFolder("files")
        val game = DirectEngine.Game("2868840", File(files, "g"), File(files, "g/a.pck"), "sts2", File(files, "g/d"))
        val plan = DirectEngine.Plan.Ready(game, DirectEngine.Paths(files, "2868840"), File(files, "u"), null)
        val env = DirectEngine.environment(plan)
        assertEquals(File(files, "direct/cache/2868840/render").absolutePath, env[DirectEngine.ENV_RENDER_CACHE_DIR])
        assertEquals("10", env[DirectEngine.ENV_STALL_DUMP])
        assertEquals(File(files, "direct/logs/stall.txt").absolutePath, env[DirectEngine.ENV_STALL_FILE])
        assertEquals("1", env[DirectEngine.ENV_TIMELINE])
        val off = DirectEngine.environment(plan, DirectEngine.parseEnv("DROIDDECK_DIRECT_STALL_DUMP=0;DROIDDECK_DIRECT_RENDER_CACHE_DIR=;DROIDDECK_DIRECT_OVERLAY_PACKS=/x/y.pck"))
        assertEquals("0", off[DirectEngine.ENV_STALL_DUMP])
        assertEquals("", off[DirectEngine.ENV_RENDER_CACHE_DIR])
        assertEquals("/x/y.pck", off[DirectTex.ENV_OVERLAYS])
    }
}
