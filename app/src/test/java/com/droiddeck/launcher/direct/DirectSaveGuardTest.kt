package com.droiddeck.launcher.direct

import com.droiddeck.launcher.direct.DirectSaveGuard.Entry
import com.droiddeck.launcher.direct.DirectSaveGuard.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DirectSaveGuardTest {
    @get:Rule val tmp = TemporaryFolder()

    /** The numbers the guard sees, set by the test instead of read from the disk. */
    private class Fake : DirectSaveGuard.Stat {
        val files = HashMap<String, Entry>()
        lateinit var root: File
        override fun stat(file: File): Entry? = files[file.relativeTo(root).path]
        /** Sets the numbers of [rel] and makes sure the file is on disk (the guard lists the real folder and asks this for the numbers). */
        fun put(rel: String, e: Entry) { File(root, rel).apply { parentFile.mkdirs(); if (!exists()) writeText("x") }; files[rel] = e }
    }

    private fun tree(vararg rel: String): File = tmp.newFolder("saves").also { root ->
        for (r in rel) File(root, r).apply { parentFile.mkdirs(); writeText("x") }
    }

    private fun profileSave(root: File, id: Int) = File(root, "steam/76561198116154904/profile.save").apply {
        parentFile.mkdirs(); writeText("""{"last_profile_id": $id, "schema_version": 2}""")
    }

    private fun fake(root: File, vararg rel: String): Fake = Fake().also { f ->
        f.root = root
        for (r in rel) f.put(r, Entry(1, 1000, 1000))
    }

    @Test fun profileOfReadsTheProfileFolder() {
        assertEquals(3, DirectSaveGuard.profileOf("steam/1/profile3/saves/current_run.save"))
        assertEquals(1, DirectSaveGuard.profileOf("steam/1/modded/profile1/saves/history/1794677745.run.backup"))
        assertNull(DirectSaveGuard.profileOf("steam/1/profile.save"))
        assertNull(DirectSaveGuard.profileOf("steam/1/settings.save"))
        assertNull("a file called profile3 is not a folder", DirectSaveGuard.profileOf("steam/1/profile3"))
    }

    @Test fun switchesAreParsedAndATypoIsRefused() {
        assertEquals(DirectSaveGuard.Mode.WARN, DirectSaveGuard.mode(null))
        assertEquals(DirectSaveGuard.Mode.WARN, DirectSaveGuard.mode(""))
        assertEquals(DirectSaveGuard.Mode.ABORT, DirectSaveGuard.mode("abort"))
        assertEquals(DirectSaveGuard.Mode.OFF, DirectSaveGuard.mode("off"))
        try { DirectSaveGuard.mode("abrot"); fail("a typo must not silently turn the guard off or on") } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("abrot")) }
        assertEquals(DirectSaveGuard.DEFAULT_MAX, DirectSaveGuard.max(null))
        assertEquals(0, DirectSaveGuard.max("0"))
        try { DirectSaveGuard.max("many"); fail() } catch (_: IllegalArgumentException) {}
        try { DirectSaveGuard.max("-1"); fail() } catch (_: IllegalArgumentException) {}
    }

    @Test fun activeProfileComesFromProfileSave() {
        val root = tmp.newFolder("t")
        profileSave(root, 3)
        File(root, "steam/76561198116154904/profile.save.backup").writeText("""{"last_profile_id": 1}""")
        assertEquals(setOf(3), DirectSaveGuard.activeProfiles(root))
        assertEquals(emptySet<Int>(), DirectSaveGuard.activeProfiles(tmp.newFolder("empty")))
    }

    @Test fun nothingChangedIsQuiet() {
        val root = tree("steam/1/profile1/saves/prefs.save", "steam/1/profile2/saves/prefs.save")
        profileSave(root, 3)
        val s = DirectSaveGuard.snapshot(root)
        val m = DirectSaveGuard.Monitor(s, 3)
        assertNull(m.poll())
        val r = m.finish()
        assertTrue(r.changes.isEmpty())
        assertFalse(r.exceeded)
        assertTrue(m.baselineLine.contains("active profile 3"))
    }

    /** Lab 6, as it happened: Profile 3 active, 100 history files and two profile-2 files gained a `.backup`. */
    @Test fun lab6RunIsCaught() {
        val names = (1..100).map { "steam/1/profile1/saves/history/${1794677745 + it}.run" } +
            listOf("steam/1/profile2/saves/prefs.save", "steam/1/profile2/saves/progress.save", "steam/1/profile3/saves/current_run.save", "steam/1/profile.save")
        val root = tree(*names.toTypedArray())
        profileSave(root, 3)
        val f = fake(root, *names.toTypedArray()); f.put("steam/1/profile.save", Entry(40, 5, 5))
        val m = DirectSaveGuard.Monitor(DirectSaveGuard.snapshot(root, f), 3, f)
        assertNull(m.poll())
        // Direct's start: .backup beside each, the rewritten profile.save and current_run
        for (n in names.filter { it.contains("profile1") || it.contains("profile2") || it.contains("profile3") }) f.put("$n.backup", Entry(1, 2000, 2000))
        File(root, "x").mkdirs()
        val first = m.poll()
        assertNotNull(first)
        assertTrue(first!!.exceeded)
        assertEquals(102, first.foreign.size)
        assertTrue(first.foreign.all { it.kind == Kind.CREATED && it.profile in setOf(1, 2) })
        assertEquals(1, first.inActive)
        assertTrue(first.summary().contains("102 files in profiles other than the active one (profile3)"))
        assertNull("announced once", m.poll())
        assertEquals(102, m.finish().foreign.size)
    }

    @Test fun limitIsInclusive() {
        val root = tree("steam/1/profile1/saves/a.save")
        profileSave(root, 3)
        val f = fake(root, "steam/1/profile1/saves/a.save")
        val m = DirectSaveGuard.Monitor(DirectSaveGuard.snapshot(root, f), 2, f)
        f.put("steam/1/profile1/saves/b.save", Entry(1, 1, 1))
        f.put("steam/1/profile1/saves/c.save", Entry(1, 1, 1))
        assertNull(m.poll())
        assertFalse(m.finish().exceeded)
        f.put("steam/1/profile1/saves/d.save", Entry(1, 1, 1))
        assertNotNull(m.poll())
    }

    @Test fun activeProfileAndLooseFilesNeverCount() {
        val root = tree("steam/1/profile3/saves/a.save", "steam/1/settings.save")
        profileSave(root, 3)
        val f = fake(root, "steam/1/profile3/saves/a.save", "steam/1/settings.save")
        val m = DirectSaveGuard.Monitor(DirectSaveGuard.snapshot(root, f), 0, f)
        for (i in 1..50) f.put("steam/1/profile3/saves/history/$i.run", Entry(1, 1, 1))
        f.put("steam/1/settings.save", Entry(9, 9, 9))
        f.put("steam/1/profile.save", Entry(9, 9, 9))
        assertNull(m.poll())
        val r = m.finish()
        assertEquals(0, r.foreign.size); assertEquals(50, r.inActive); assertEquals(2, r.outside)
    }

    @Test fun anIdenticalRewriteIsSeenThroughTheChangeTime() {
        // The game copies the cloud bytes over the file and sets the old modification time back: size and mtime match, ctime does not.
        val root = tree("steam/1/profile1/saves/history/1.run")
        profileSave(root, 3)
        val f = fake(root, "steam/1/profile1/saves/history/1.run")
        val m = DirectSaveGuard.Monitor(DirectSaveGuard.snapshot(root, f), 0, f)
        f.put("steam/1/profile1/saves/history/1.run", Entry(1, 1000, 5000))
        val r = m.poll()
        assertNotNull(r)
        assertEquals(listOf(Kind.REWRITTEN), r!!.foreign.map { it.kind })
    }

    @Test fun deletionsCount() {
        val root = tree("steam/1/profile1/saves/a.save", "steam/1/profile1/saves/b.save")
        profileSave(root, 3)
        val f = fake(root, "steam/1/profile1/saves/a.save", "steam/1/profile1/saves/b.save")
        val m = DirectSaveGuard.Monitor(DirectSaveGuard.snapshot(root, f), 1, f)
        f.files.clear()
        val r = m.poll()
        assertNotNull(r)
        assertEquals(listOf(Kind.DELETED, Kind.DELETED), r!!.foreign.map { it.kind })
    }

    @Test fun switchingProfileInTheGameIsNotAnAlarm() {
        val root = tree("steam/1/profile1/saves/a.save", "steam/1/profile3/saves/a.save")
        val ps = profileSave(root, 3)
        val f = fake(root, "steam/1/profile1/saves/a.save", "steam/1/profile3/saves/a.save")
        val m = DirectSaveGuard.Monitor(DirectSaveGuard.snapshot(root, f), 0, f)
        ps.writeText("""{"last_profile_id": 1}""")
        for (i in 1..10) f.put("steam/1/profile1/saves/history/$i.run", Entry(1, 1, 1))
        assertNull(m.poll())
    }

    @Test fun aSlowLeakAfterTheAlarmIsHeardAgain() {
        val root = tree("steam/1/profile1/saves/a.save")
        profileSave(root, 3)
        val f = fake(root, "steam/1/profile1/saves/a.save")
        val m = DirectSaveGuard.Monitor(DirectSaveGuard.snapshot(root, f), 3, f)
        for (i in 1..4) f.put("steam/1/profile1/saves/n$i", Entry(1, 1, 1))
        assertEquals(4, m.poll()!!.foreign.size)
        for (i in 5..20) f.put("steam/1/profile1/saves/n$i", Entry(1, 1, 1))
        assertNull(m.poll())
        for (i in 21..40) f.put("steam/1/profile1/saves/n$i", Entry(1, 1, 1))
        assertEquals(40, m.poll()!!.foreign.size)
    }

    @Test fun logsFolderIsNotWatched() {
        val root = tree("steam/1/profile1/saves/a.save", "logs/godot.log")
        val s = DirectSaveGuard.snapshot(root)
        assertFalse(s.entries.keys.any { it.startsWith("logs/") })
        assertTrue(s.entries.containsKey("steam/1/profile1/saves/a.save"))
    }

    @Test fun pollingIsFastAtFirstThenSlow() {
        assertEquals(100, DirectSaveGuard.pollIntervalMs(0))
        assertEquals(2000, DirectSaveGuard.pollIntervalMs(5 * 60_000))
    }

    /** The real file system through java.nio: a new file, a chmod (change time only) and a size change are all seen. */
    @Test fun realFilesNewChmodedAndResized() {
        val root = tree("steam/1/profile1/saves/a.save", "steam/1/profile1/saves/b.save", "steam/1/profile1/saves/c.save")
        profileSave(root, 3)
        val s = DirectSaveGuard.snapshot(root)
        assertEquals(4, s.entries.size)
        val m = DirectSaveGuard.Monitor(s, 0)
        assertNull(m.poll())
        Thread.sleep(50)
        File(root, "steam/1/profile1/saves/new.save.backup").writeText("y")
        File(root, "steam/1/profile1/saves/a.save").setReadable(true, true).also { File(root, "steam/1/profile1/saves/a.save").setExecutable(true, true) }
        File(root, "steam/1/profile1/saves/b.save").writeText("longer than before")
        val r = m.finish()
        val byPath = r.foreign.associate { it.path.substringAfterLast('/') to it.kind }
        assertEquals(Kind.CREATED, byPath["new.save.backup"])
        assertEquals(Kind.REWRITTEN, byPath["a.save"])
        assertEquals(Kind.REWRITTEN, byPath["b.save"])
        assertFalse(byPath.containsKey("c.save"))
    }
}
