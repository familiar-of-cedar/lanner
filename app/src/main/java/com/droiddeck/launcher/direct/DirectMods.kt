package com.droiddeck.launcher.direct

import java.io.File

/**
 * Mods do not load in Lanner Direct yet: Harmony, which the game's mod loader patches with, does not patch on the Android
 * Mono runtime (NotImplementedException from HarmonyLib.PatchFunctions.UpdateWrapper; issue #23, docs/direct/aot-2.md and
 * docs/direct/engine-1.md). The standard engine (container) is the one for modded runs. This only looks for mods and never
 * reads or copies one: a launch with mods installed gets a visible warning and a log line instead of failing silently.
 *
 * Where the game keeps them (from the game's own strings and the community layout; the exact folder is INFERRED, the lab
 * confirms it on a modded install): a `mods` folder next to the game's files, one in the game's user folder, and Steam's
 * workshop content for the app in the library that holds the game.
 */
object DirectMods {
    const val ISSUE = "https://github.com/familiar-of-cedar/lanner/issues/23"
    const val WARNING = "Mods do not load in Direct yet (Harmony does not patch on the Android Mono runtime). " +
        "Use the standard engine for modded runs."

    /** Folders that exist and have at least one entry; presence only. */
    fun find(installDir: File, userDir: File, library: File?, appId: String): List<File> {
        val candidates = listOfNotNull(
            File(installDir, "mods"), File(userDir, "mods"),
            library?.let { File(it, "steamapps/workshop/content/$appId") })
        return candidates.filter { dir -> dir.isDirectory && !dir.list().isNullOrEmpty() }
    }
}
