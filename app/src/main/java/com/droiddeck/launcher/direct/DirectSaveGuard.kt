package com.droiddeck.launcher.direct

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.FileTime

/**
 * A tripwire on the owner's save data (lab 6, issue #14, docs/direct/save-time-1.md): Direct's first start with Steam
 * on copied all 108 cloud files over the local save mirror and left 102 new `.backup` files, 100 of them in a profile
 * that was not the one being played. The cause is fixed in the engine (patches/android_direct_mtime.py), but this
 * guard does not depend on the fix, on the game's sync logic or on any time: it lists the save tree before the engine
 * starts and compares while it runs and at exit.
 *
 * What counts: a file under a `profile<N>` folder whose N is not the active profile (the `last_profile_id` of every
 * `profile.save` in the tree, read at the start and again at each check, so switching profiles in the game is not an
 * alarm) that was created, deleted, or changed in size, modification time or inode change time. The change time is
 * in the comparison on purpose: the game's cloud copy rewrites a file with the same bytes and then sets the old
 * modification time back, which size and mtime alone cannot see. Files outside any profile folder (`profile.save`,
 * `settings.save`, the index) and the active profile's own files are the game's normal business and never count.
 *
 * This detects; it does not prevent. The first writes have happened by the time the check sees them (the poll is
 * 100 ms for the first two minutes). Prevention is the engine fix, or running the first sessions on a copy of the tree.
 *
 * Switches (environment of the engine process, `--es direct_env "K=V;K=V"`):
 *  - `DROIDDECK_DIRECT_SAVE_GUARD`: `warn` (default; log + toast), `abort` (also kills the engine process when the limit
 *    is passed: a lab run that must stop on a save surprise), `off`.
 *  - `DROIDDECK_DIRECT_SAVE_GUARD_MAX`: how many such files are tolerated (default [DEFAULT_MAX]).
 */
object DirectSaveGuard {
    const val ENV_MODE = "DROIDDECK_DIRECT_SAVE_GUARD"
    const val ENV_MAX = "DROIDDECK_DIRECT_SAVE_GUARD_MAX"
    const val DEFAULT_MAX = 3
    const val TAG = "DirectSaveGuard"

    enum class Mode { OFF, WARN, ABORT }

    /** Unset or empty = warn; `off`/`0`/`false`, `warn`/`1`/`true`, `abort`/`kill`; anything else is refused (a typo must not silently disable a safety). */
    fun mode(raw: String?): Mode = when (raw?.trim()?.lowercase().orEmpty()) {
        "", "warn", "1", "true", "on" -> Mode.WARN
        "off", "0", "false" -> Mode.OFF
        "abort", "kill" -> Mode.ABORT
        else -> throw IllegalArgumentException("$ENV_MODE=$raw is not supported: use warn (default), abort or off")
    }

    fun max(raw: String?): Int {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return DEFAULT_MAX
        return s.toIntOrNull()?.takeIf { it >= 0 } ?: throw IllegalArgumentException("$ENV_MAX=$raw is not a count (0 or more)")
    }

    data class Entry(val size: Long, val mtimeMs: Long, val ctimeMs: Long)

    /** Where a file's numbers come from: java.nio on a desktop JVM, `android.system.Os.lstat` on the phone. Null = gone. */
    fun interface Stat { fun stat(file: File): Entry? }

    /** `unix:ctime` through java.nio (desktop JVMs); where the view is missing the change time is the modification time (the host passes its own [Stat] on Android). */
    val nioStat = Stat { f ->
        try {
            val m = Files.readAttributes(f.toPath(), "unix:size,lastModifiedTime,ctime", LinkOption.NOFOLLOW_LINKS)
            Entry((m["size"] as Number).toLong(), (m["lastModifiedTime"] as FileTime).toMillis(), (m["ctime"] as FileTime).toMillis())
        } catch (_: java.nio.file.NoSuchFileException) {
            null
        } catch (_: Exception) {
            if (f.exists()) Entry(f.length(), f.lastModified(), f.lastModified()) else null
        }
    }

    class Snapshot(val root: File, val entries: Map<String, Entry>, val active: Set<Int>)

    /** `profile<N>` folder of a relative path (`steam/123/profile3/saves/x.run` is 3), or null for files outside any profile folder. */
    fun profileOf(relative: String): Int? =
        relative.split('/').dropLast(1).firstNotNullOfOrNull { Regex("""profile(\d+)""").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }

    /** The profile numbers named by `"last_profile_id"` in each `profile.save` under [root] (more than one when modded and vanilla trees both exist). */
    fun activeProfiles(root: File): Set<Int> = root.walkTopDown().maxDepth(6)
        .filter { it.isFile && it.name == "profile.save" }
        .mapNotNull { f -> runCatching { Regex(""""last_profile_id"\s*:\s*(\d+)""").find(f.readText())?.groupValues?.get(1)?.toInt() }.getOrNull() }
        .toSet()

    fun snapshot(root: File, stat: Stat = nioStat, limit: Int = 50_000): Snapshot {
        val entries = LinkedHashMap<String, Entry>()
        if (root.isDirectory) {
            for (f in root.walkTopDown().onEnter { it.name != "logs" || it == root }.filter { it.isFile }) {
                if (entries.size >= limit) break
                val e = stat.stat(f) ?: continue
                entries[f.relativeTo(root).path.replace(File.separatorChar, '/')] = e
            }
        }
        return Snapshot(root, entries, activeProfiles(root))
    }

    enum class Kind { CREATED, REWRITTEN, DELETED }
    data class Change(val path: String, val kind: Kind, val profile: Int?)

    class Report(val active: Set<Int>, val changes: List<Change>, val max: Int) {
        /** Changes in profile folders other than the active ones: the ones that count. */
        val foreign: List<Change> = changes.filter { it.profile != null && it.profile !in active }
        val exceeded: Boolean get() = foreign.size > max
        val inActive: Int get() = changes.count { it.profile != null && it.profile in active }
        val outside: Int get() = changes.count { it.profile == null }

        fun summary(): String {
            val n = { k: Kind -> foreign.count { it.kind == k } }
            return "${foreign.size} files in profiles other than the active one (${active.sorted().joinToString { "profile$it" }.ifEmpty { "none found" }}): " +
                "${n(Kind.CREATED)} created, ${n(Kind.REWRITTEN)} rewritten, ${n(Kind.DELETED)} deleted; limit $max; " +
                "$inActive in the active profile, $outside outside any profile folder"
        }

        fun details(maxLines: Int = 40): String = foreign.take(maxLines).joinToString("\n") { "  ${it.kind.name.lowercase()} ${it.path}" } +
            if (foreign.size > maxLines) "\n  ... and ${foreign.size - maxLines} more" else ""
    }

    /** Compares [before] with the tree as it is now. A profile is active if it was at the start or is now. */
    fun compare(before: Snapshot, max: Int, stat: Stat = nioStat, limit: Int = 50_000): Report {
        val now = snapshot(before.root, stat, limit)
        val changes = ArrayList<Change>()
        for ((p, e) in now.entries) {
            val old = before.entries[p]
            if (old == null) changes += Change(p, Kind.CREATED, profileOf(p))
            else if (old != e) changes += Change(p, Kind.REWRITTEN, profileOf(p))
        }
        for (p in before.entries.keys) if (p !in now.entries) changes += Change(p, Kind.DELETED, profileOf(p))
        return Report(before.active + now.active, changes, max)
    }

    /**
     * The guard's state for one engine run: take [start] before the engine is up, call [poll] repeatedly (it is cheap),
     * and [finish] at exit. [poll] returns a report only the first time the limit is passed (and again if the count
     * then grows by [GROWTH] more files, so a slow leak after the first alarm is still heard), so callers can act on it.
     */
    class Monitor(private val before: Snapshot, private val max: Int, private val stat: Stat = nioStat) {
        private var announced = -1
        val baselineLine: String get() = "baseline: ${before.entries.size} files, ${before.entries.values.sumOf { it.size }} bytes under ${before.root}; " +
            "active profile ${before.active.sorted().joinToString { it.toString() }.ifEmpty { "unknown" }}; limit $max"

        fun poll(): Report? {
            val r = compare(before, max, stat)
            if (!r.exceeded || (announced >= 0 && r.foreign.size < announced + GROWTH)) return null
            announced = r.foreign.size
            return r
        }

        fun finish(): Report = compare(before, max, stat)
    }

    private const val GROWTH = 25

    /** Poll interval: fast while the game's start-up sync can happen, slow after. */
    fun pollIntervalMs(sinceStartMs: Long): Long = if (sinceStartMs < 120_000) 100 else 2_000
}
