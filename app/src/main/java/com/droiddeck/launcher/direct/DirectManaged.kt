package com.droiddeck.launcher.direct

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * The managed assembly Direct brings itself: the Linux build of Steamworks.NET (MIT, third party, not game code; see
 * docs/direct/steam-2.md and docs/third-party/steamworks-net/NOTICE). It travels in the APK as `assets/direct/managed/`
 * (only in builds that include the engine), is copied to `<files>/direct/managed/<appid>/` before the launch folder is
 * composed (where [DirectCompose.compose] takes it as a replacement for the game's own assembly of that name), and is
 * checked against the sha256 recorded in the build (`BuildConfig.DIRECT_STEAMWORKS_NET_SHA256`, written by
 * app/build.gradle from the pinned fetch script's output) before and after composing. Plain JVM so it is unit tested.
 */
object DirectManaged {
    const val ASSEMBLY = "Steamworks.NET.dll"
    const val LICENSE = "Steamworks.NET.LICENSE.txt"
    const val ASSET_DIR = "direct/managed"

    /** What the build recorded: the release the file came from and the sha256 of the assembly. */
    class Pinned(val release: String, val sha256: String) {
        val known get() = sha256.isNotEmpty()
    }

    /** Thrown with a message meant for the screen and the log. */
    class Mismatch(message: String) : IllegalStateException(message)

    fun sha256(file: File): String = file.inputStream().use { sha256(it) }

    fun sha256(input: InputStream): String {
        val d = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        while (true) { val n = input.read(buf); if (n <= 0) break; d.update(buf, 0, n) }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Puts the assembly and its licence from the APK's assets into [managedDir], replacing what is there (a file left by
     * hand or by an older build). The bytes are hashed while they are copied and compared with [pinned]; a wrong asset is
     * never left in place. [open] opens an asset by its path under [ASSET_DIR] (`context.assets::open`).
     * Skips the copy when the file already has the pinned sha256.
     */
    fun install(open: (String) -> InputStream, managedDir: File, pinned: Pinned): File {
        if (!pinned.known) {
            throw Mismatch("This build does not record a sha256 for the $ASSEMBLY it ships, so Direct cannot check it. Rebuild with -PdirectSteamworksNetDir.")
        }
        managedDir.mkdirs()
        val target = File(managedDir, ASSEMBLY)
        if (!(target.isFile && sha256(target) == pinned.sha256)) {
            val temp = File(managedDir, "$ASSEMBLY.part")
            try {
                open("$ASSET_DIR/$ASSEMBLY").use { src -> temp.outputStream().use { src.copyTo(it) } }
            } catch (e: java.io.IOException) {
                temp.delete()
                throw Mismatch("This build does not carry the Linux $ASSEMBLY ($ASSET_DIR/$ASSEMBLY is missing from the APK): ${e.message}")
            }
            val got = sha256(temp)
            if (got != pinned.sha256) {
                temp.delete()
                throw Mismatch("The $ASSEMBLY in the APK has sha256 $got, the build recorded ${pinned.sha256} (Steamworks.NET ${pinned.release}). Refusing to use it.")
            }
            target.delete()
            if (!temp.renameTo(target)) { temp.copyTo(target, overwrite = true); temp.delete() }
        }
        try {
            open("$ASSET_DIR/$LICENSE").use { src -> File(managedDir, LICENSE).outputStream().use { src.copyTo(it) } }
        } catch (e: java.io.IOException) {
            throw Mismatch("This build does not carry Steamworks.NET's licence text ($ASSET_DIR/$LICENSE): ${e.message}")
        }
        return target
    }

    /**
     * The match check after composing: the copy in [managedDir] must be the pinned file, and the assembly in the launch
     * folder [composed] must be exactly what [DirectCompose] makes of that file for [machine] (the Linux build is an
     * x86-64 IL image, so the composer relabels its header as it does the game's own; everything else is byte for byte).
     * Returns null when everything matches, else the message to refuse with.
     */
    fun verify(managedDir: File, composed: File, pinned: Pinned, machine: Int = DirectCompose.ARM64): String? {
        if (!pinned.known) return "This build records no sha256 for $ASSEMBLY."
        val copy = File(managedDir, ASSEMBLY)
        if (!copy.isFile) return "$copy is missing."
        val have = sha256(copy)
        if (have != pinned.sha256) return "$copy has sha256 $have, expected ${pinned.sha256} (Steamworks.NET ${pinned.release}); not using it."
        if (!composed.isFile) return "The launch folder has no $ASSEMBLY."
        val bytes = copy.readBytes()
        val expected = DirectCompose.portable(bytes, machine)?.first ?: bytes
        val want = MessageDigest.getInstance("SHA-256").digest(expected).joinToString("") { "%02x".format(it) }
        val got = sha256(composed)
        if (got != want) return "The launch folder's $ASSEMBLY (sha256 $got) is not the pinned Steamworks.NET ${pinned.release} ($have) as composed ($want); not starting."
        return null
    }
}
