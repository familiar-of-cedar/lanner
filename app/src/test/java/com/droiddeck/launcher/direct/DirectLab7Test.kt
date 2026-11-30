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

/** What lab 7 added to the host: the Steam environment defaults, the proxy switch, the save guard with a copied user folder. */
class DirectLab7Test {
    @get:Rule val tmp = TemporaryFolder()

    private fun plan(withShim: Boolean = true): DirectEngine.Plan.Ready {
        val files = tmp.newFolder("data/user/0/chat.comb.lanner/files")
        val game = DirectEngine.Game("2868840", File(files, "g"), File(files, "g/a.pck"), "sts2", File(files, "g/d"))
        val paths = DirectEngine.Paths(files, "2868840")
        return DirectEngine.Plan.Ready(game, paths, File(paths.guestHome, ".local/share/SlayTheSpire2"),
            if (withShim) File(paths.native, "libsteam_api.so") else null)
    }

    // a. path translation prefix
    @Test fun rootPrefixIsTheRealFilesDirPlusLinuxfsWhenAShimIsThere() {
        val p = plan()
        val env = DirectEngine.environment(p)
        assertEquals(File(p.paths.files, "linuxfs").absolutePath, env[DirectEngine.ENV_STEAM_ROOT_PREFIX])
        assertTrue(env.getValue(DirectEngine.ENV_STEAM_ROOT_PREFIX).endsWith("/chat.comb.lanner/files/linuxfs"))
        assertFalse("derived from the folder it was given, not a fixed user 0 path",
            DirectEngine.environment(DirectEngine.Plan.Ready(p.game, DirectEngine.Paths(File("/data/user/10/chat.comb.lanner/files"), "2868840"), p.userDir, p.shim))
                .getValue(DirectEngine.ENV_STEAM_ROOT_PREFIX).contains("/user/0/"))
    }

    @Test fun rootPrefixCanBeOverriddenOrEmptiedThroughDirectEnv() {
        val p = plan()
        val env = DirectEngine.environment(p, DirectEngine.parseEnv("LANNER_STEAM_ROOT_PREFIX=/data/data/chat.comb.lanner/files/linuxfs;LANNER_STEAM_PATH_MAP=/a=/b"))
        assertEquals("/data/data/chat.comb.lanner/files/linuxfs", env[DirectEngine.ENV_STEAM_ROOT_PREFIX])
        assertEquals("/a=/b", env["LANNER_STEAM_PATH_MAP"])
        assertEquals("", DirectEngine.environment(p, DirectEngine.parseEnv("LANNER_STEAM_ROOT_PREFIX="))[DirectEngine.ENV_STEAM_ROOT_PREFIX])
    }

    @Test fun noSteamSettingsWithoutAShim() {
        val env = DirectEngine.environment(plan(withShim = false))
        assertFalse(env.containsKey(DirectEngine.ENV_STEAM_ROOT_PREFIX)); assertFalse(env.containsKey(DirectEngine.ENV_STEAM_SOCKET))
    }

    // b. socket
    @Test fun socketDefaultsToTheLaunchersPathSeenFromAndroidAndCanBeOverridden() {
        val p = plan()
        assertEquals(File(p.paths.files, "linuxfs/tmp/lst.sock").absolutePath, DirectEngine.environment(p)[DirectEngine.ENV_STEAM_SOCKET])
        assertEquals("/tmp/lst.sock", DirectEngine.GUEST_STEAM_SOCKET)
        assertEquals("/x/other.sock", DirectEngine.environment(p, DirectEngine.parseEnv("LANNER_STEAM_SOCKET=/x/other.sock"))[DirectEngine.ENV_STEAM_SOCKET])
    }

    @Test fun theProxyLaunchersSocketIsTheSameOneTheShimGets() {
        val argv = DirectSteamProxy.startArgv("2868840", emptyMap())
        assertEquals(DirectEngine.GUEST_STEAM_SOCKET, argv[argv.indexOf("--socket") + 1])
    }

    // c. proxy switch
    @Test fun proxySwitchIsOffUnlessAuto() {
        assertFalse(DirectSteamProxy.enabled(null)); assertFalse(DirectSteamProxy.enabled("")); assertFalse(DirectSteamProxy.enabled("off")); assertFalse(DirectSteamProxy.enabled("0"))
        assertTrue(DirectSteamProxy.enabled("auto")); assertTrue(DirectSteamProxy.enabled(" AUTO "))
        try { DirectSteamProxy.enabled("autoo"); fail() } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("auto")) }
    }

    @Test fun proxyCommandLinesMatchTheDocumentedOnes() {
        val argv = DirectSteamProxy.startArgv("2868840", emptyMap())
        assertEquals(listOf("/opt/lanner-steam/lanner-steam-run", "--detach", "--app", "2868840", "--socket", "/tmp/lst.sock",
            "--lib", "/opt/lanner-steam/valve/libsteam_api64.so", "--proxy", "/opt/lanner-steam/lanner-steam-proxy",
            "--wait-ms", "90000", "--log", "/tmp/lanner-steam-2868840.log"), argv)
        val moved = DirectSteamProxy.startArgv("1", mapOf(DirectSteamProxy.ENV_DIR to "/x/steam/", DirectSteamProxy.ENV_WAIT_MS to "5000"))
        assertEquals("/x/steam/lanner-steam-run", moved[0]); assertEquals("5000", moved[moved.indexOf("--wait-ms") + 1])
        assertEquals(listOf("/opt/lanner-steam/lanner-steam-run", "--stop", "--socket", "/tmp/lst.sock"), DirectSteamProxy.stopArgv(emptyMap()))
        try { DirectSteamProxy.waitMs("10"); fail() } catch (e: IllegalArgumentException) {}
    }

    @Test fun proxyAnswerIsParsed() {
        assertEquals("proxy pid 4242", (DirectSteamProxy.outcome(0, "x\nproxy pid 4242\n", "") as DirectSteamProxy.Outcome.Started).line)
        val bad = DirectSteamProxy.outcome(3, "", "no game connected in time") as DirectSteamProxy.Outcome.Failed
        assertTrue(bad.reason.contains("exited with 3") && bad.reason.contains("no game connected"))
        assertTrue((DirectSteamProxy.outcome(null, "", "") as DirectSteamProxy.Outcome.Failed).reason.contains("no status"))
    }

    // d. save guard abort together with a copied user folder
    @Test fun userDirOverrideReachesTheEngineAndTheGuardWatchesIt() {
        val p = plan()
        val copy = tmp.newFolder("copy")
        val extra = DirectEngine.parseEnv("DROIDDECK_DIRECT_SAVE_GUARD=abort;DROIDDECK_DIRECT_USER_DIR=${copy.absolutePath}")
        val env = DirectEngine.environment(p, extra)
        assertEquals(copy.absolutePath, env[DirectEngine.ENV_USER_DIR])
        assertEquals("abort", env[DirectSaveGuard.ENV_MODE])
        assertEquals(copy, DirectEngine.effectiveUserDir(p, extra))
        assertEquals(DirectSaveGuard.Mode.ABORT, DirectSaveGuard.mode(env[DirectSaveGuard.ENV_MODE]))
        assertNull(DirectEngine.saveGuardProblem(p, extra))
        // the engine-side guard reads exactly that folder: an edit in a foreign profile of the copy is seen
        File(copy, "steam/1/profile1/saves").mkdirs(); File(copy, "steam/1/profile1/profile.save").writeText("""{"last_profile_id": 1}""")
        val monitor = DirectSaveGuard.Monitor(DirectSaveGuard.snapshot(File(env.getValue(DirectEngine.ENV_USER_DIR))), 0)
        File(copy, "steam/1/profile2/saves").mkdirs(); File(copy, "steam/1/profile2/saves/x.run").writeText("a")
        assertTrue(monitor.poll()?.exceeded == true)
    }

    @Test fun abortWithAMissingFolderIsRefusedButWarnAndOffAreNot() {
        val p = plan()
        val missing = File(tmp.root, "nope").absolutePath
        val abort = DirectEngine.saveGuardProblem(p, DirectEngine.parseEnv("DROIDDECK_DIRECT_SAVE_GUARD=abort;DROIDDECK_DIRECT_USER_DIR=$missing"))
        assertTrue(abort!!.contains("abort") && abort.contains(missing))
        assertTrue(DirectEngine.saveGuardProblem(p, emptyMap<String, String>()) == null)
        assertNull(DirectEngine.saveGuardProblem(p, DirectEngine.parseEnv("DROIDDECK_DIRECT_USER_DIR=$missing")))
        assertNull(DirectEngine.saveGuardProblem(p, DirectEngine.parseEnv("DROIDDECK_DIRECT_SAVE_GUARD=off;DROIDDECK_DIRECT_USER_DIR=$missing")))
        // abort with the default folder before the game has ever run: also refused (there is nothing to protect or watch)
        assertTrue(DirectEngine.saveGuardProblem(p, DirectEngine.parseEnv("DROIDDECK_DIRECT_SAVE_GUARD=abort"))!!.contains("no saves yet"))
    }
}
