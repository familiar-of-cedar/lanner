package com.droiddeck.launcher.update

import java.security.MessageDigest

/**
 * Which signing certificates the self-updater accepts on a downloaded APK, free of Android so the JVM can test it.
 * Digests are lowercase hex SHA-256 of the DER certificate, the form `apksigner --print-certs` prints.
 *
 * Android enforces the same-signer rule at install time; this is the app's own, earlier check, so a build signed with
 * the public AOSP test key is never staged, never handed to an installer and never pushed over Wireless debugging as
 * an update to a release install, whatever the platform would say.
 */
object SignerPolicy {
    /** The AOSP test key that is committed to the repository. Anything signed only with it proves nothing. */
    const val TESTKEY_SHA256 = "a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc"

    fun sha256Hex(certificate: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(certificate).joinToString("") { "%02x".format(it) }

    /**
     * Null when the candidate may replace the installed build, otherwise why not.
     *
     * [installed] and [candidate] are the current signer digests of each APK; [candidateHistory] is the candidate's
     * rotation lineage (oldest first, ending in its current signer), empty or equal to [candidate] without rotation.
     * [pin] is the release key's digest compiled into this build, empty while none has been chosen. [lab] is a lab
     * build: it keeps the test key and never takes the release, whatever it is offered.
     */
    fun refusal(
        installed: Set<String>,
        candidate: Set<String>,
        candidateHistory: List<String>,
        pin: String,
        lab: Boolean,
    ): String? {
        val ours = installed.map { it.lowercase() }.toSet()
        val theirs = candidate.map { it.lowercase() }.toSet()
        val wanted = pin.trim().lowercase()
        if (ours.isEmpty()) return "own signing certificate unavailable"
        if (theirs.isEmpty()) return "the APK carries no signing certificate"
        val oursIsTestkey = ours == setOf(TESTKEY_SHA256)
        val theirsIsTestkey = TESTKEY_SHA256 in theirs
        // A release install never takes a build the public key could have signed.
        if (!oursIsTestkey && theirsIsTestkey) return "signed with the public test key, which a release install never accepts"
        if (lab || wanted.isEmpty()) {
            return if (ours == theirs) null else "signing certificates differ"
        }
        // A pinned release channel: only the pinned key may sign what is installed.
        if (theirs != setOf(wanted)) {
            return if (theirsIsTestkey) "signed with the public test key, not the release key" else "not signed with the release key"
        }
        if (ours == theirs) return null
        // Hand-over: the release key signs, and its lineage names every certificate this install has.
        if (candidateHistory.map { it.lowercase() }.containsAll(ours)) return null
        return "the release key's lineage does not include this install's certificate"
    }
}
