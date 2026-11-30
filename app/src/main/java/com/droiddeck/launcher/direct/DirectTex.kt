package com.droiddeck.launcher.direct

import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * The ASTC overlay pack for a game whose own pack carries BC textures (docs/direct/engine-mem-1.md).
 *
 * `tools/direct/tex/direct_texpack.py` builds `astc-<key>.pck` from the owner's copy of the game, on the desktop or in the phone's
 * rootfs; `<key>` is the fingerprint of the game pack's directory. The file is used only when it sits in `<files>/direct/tex/<appid>/`
 * under the name the installed pack's key gives, so after a game update it is simply not found. Nothing here writes to the game's pack.
 */
object DirectTex {
    /** unset or `auto`: mount a matching overlay when there is one; `off`: never. */
    const val ENV_MODE = "DROIDDECK_DIRECT_TEX"
    const val ENV_OVERLAYS = "DROIDDECK_DIRECT_OVERLAY_PACKS"

    class Choice(val env: Map<String, String>, val line: String)

    /** The first 16 hex digits of the SHA-256 of the pack's directory, as `direct_texpack.py key` prints it; null if this is not a plain format-3 pack. */
    fun packKey(pack: File): String? {
        return runCatching {
            readKey(pack)
        }.getOrNull()
    }

    private fun readKey(pack: File): String? {
        FileInputStream(pack).use { raw ->
            val head = ByteArray(40)
            DataInputStream(raw).readFully(head)
            val h = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            if (head[0] != 'G'.code.toByte() || head[1] != 'D'.code.toByte() || head[2] != 'P'.code.toByte() || head[3] != 'C'.code.toByte()) return null
            if (h.getInt(4) != 3 || (h.getInt(20) and 5) != 0) return null
            raw.channel.position(h.getLong(32))
            val input = DataInputStream(raw.buffered(1 shl 16))
            val digest = MessageDigest.getInstance("SHA-256")
            val word = ByteArray(4)
            input.readFully(word); digest.update(word)
            val count = ByteBuffer.wrap(word).order(ByteOrder.LITTLE_ENDIAN).int
            if (count < 0 || count > 2_000_000) return null
            val rest = ByteArray(36)
            repeat(count) {
                input.readFully(word); digest.update(word)
                val length = ByteBuffer.wrap(word).order(ByteOrder.LITTLE_ENDIAN).int
                if (length < 0 || length > 4096) return null
                val name = ByteArray(length)
                input.readFully(name); digest.update(name)
                input.readFully(rest); digest.update(rest)
            }
            return digest.digest().take(8).joinToString("") { "%02x".format(it) }
        }
    }

    fun overlayName(key: String) = "astc-$key.pck"

    fun choose(pack: File, dir: File, extra: Map<String, String>): Choice {
        val mode = extra[ENV_MODE]?.trim()?.lowercase().orEmpty()
        if (mode != "" && mode != "auto" && mode != "off") throw IllegalArgumentException("$ENV_MODE=$mode is not supported: use auto or off")
        if (mode == "off") return Choice(emptyMap(), "textures: $ENV_MODE=off, the game's own (BC textures are expanded to RGBA8 on a GPU without BC)")
        val key = packKey(pack) ?: return Choice(emptyMap(), "textures: ${pack.name} is not a pack this build can fingerprint; the game's own")
        val overlay = File(dir, overlayName(key))
        if (!overlay.isFile || overlay.length() < 104) {
            val others = dir.listFiles { f -> f.isFile && f.name.startsWith("astc-") && f.name.endsWith(".pck") }.orEmpty().map { it.name }
            return Choice(emptyMap(), "textures: no ASTC overlay for pack key $key in $dir" +
                (if (others.isEmpty()) "" else " (found ${others.joinToString()}: built from another version of the game)") + "; the game's own")
        }
        return Choice(mapOf(ENV_OVERLAYS to overlay.absolutePath), "textures: ASTC overlay ${overlay.name} (${overlay.length() / 1_000_000} MB) mounted over ${pack.name}")
    }
}
