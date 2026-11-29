package com.droiddeck.launcher.agent

import android.content.Context
import android.provider.Settings

/**
 * The device fingerprint the server pre-approves: SHA-256 of "lanner-device-v1|" + Settings.Secure.ANDROID_ID, lowercase hex.
 *
 * ANDROID_ID is per signing key, user and device, so the hash survives reinstalls signed with the same key. The raw id
 * never leaves the phone and never goes in the repository: only this hash is compiled into the APK ([OWNER_DEVICES]) or
 * sent to the server. The salt is public (it is in this file), so the hash is a label, not a secret.
 */
object DeviceFingerprint {
    const val SALT = "lanner-device-v1"

    /** A value some devices report for every install: it identifies nothing, so it gives no fingerprint. */
    private const val SHARED_ID = "9774d56d682e549c"

    /**
     * Cedar's own devices. An install whose fingerprint is here skips every notice and pairs itself with the server.
     * The server must also know the hash (`lanner-lab devices add <name> <fp>`), or the pairing waits for approval.
     */
    val OWNER_DEVICES: Set<String> = setOf(
        // px10 (Pixel 10, Cedar's daily phone): added from the `deviceid` remote method.
        // 10a (Pixel 10a, Claude's lab phone): placeholder, to be read from forgespire.
    )

    fun hash(androidId: String?): String? {
        val id = androidId?.trim()?.takeIf { it.isNotEmpty() && it != SHARED_ID } ?: return null
        return RemotePairing.sha256Hex("$SALT|$id")
    }

    fun of(context: Context): String? =
        hash(Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID))

    fun isOwner(context: Context): Boolean = of(context)?.let { it in OWNER_DEVICES } == true
}
