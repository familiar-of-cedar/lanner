package com.droiddeck.launcher.direct

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

/**
 * Builds the folder the Direct engine runs a game's C# from (DROIDDECK_DIRECT_DOTNET_DIR): the kit (the .NET runtime,
 * its framework and stock GodotSharp), the game's own managed assemblies made portable, ahead-of-time images and extra
 * native libraries. The phone-side twin of tools/direct/engine/compose.py; plain files, same uid, no container.
 *
 * Nothing native is taken from the game, and no Steam library is ever put there by this class: [natives] is where the
 * Steamworks shim comes in, by name, when its owner has installed one.
 */
object DirectCompose {
    const val ARM64 = 0xAA64
    const val AMD64 = 0x8664
    private const val ILONLY = 0x1
    private const val IL_LIBRARY = 0x4
    private const val EXCEPTION_DIRECTORY = 3
    private const val BASE_RELOCATIONS = 5
    private val ENGINE_ASSEMBLIES = setOf("godotsharp.dll", "godotsharp.xml", "godotplugins.dll")

    /**
     * Our pre-init assembly (tools/direct/mono-init/preinit, in the kit; GPLv3, no game code). When the kit carries it the
     * launch folder's `direct.properties` names it in `STARTUP_HOOKS`, so the .NET runtime runs it before any game code: on
     * Mono it reorders the game's generated model list (docs/direct/mono-init-1.md), on CoreCLR it does nothing.
     * `DROIDDECK_DIRECT_PREINIT=0` in the launch environment turns it off without recomposing.
     */
    const val PREINIT = "Lanner.Direct.PreInit"

    class MixedMode : Exception("mixed-mode (native C++) assembly")

    class Pe(val machine: Int, val machineAt: Int, val flags: Int, val flagsAt: Int, val directoriesAt: Int,
             val vtableFixups: Boolean, val nativeHeaderAt: Int, val readyToRun: Boolean)

    class Report(val assembly: String, val kitFiles: Int, val gameAssemblies: List<String>, val patched: Map<String, String>,
                 val mixedMode: List<String>, val aotImages: List<String>, val natives: List<String>, val reused: Boolean,
                 val replaced: List<String> = emptyList()) {
        fun line() = "$assembly: $kitFiles kit files, ${gameAssemblies.size} game assemblies (${patched.size} made portable), " +
            "${aotImages.size} ahead-of-time images, native ${natives.ifEmpty { listOf("none") }.joinToString(",")}" +
            (if (replaced.isEmpty()) "" else ", replaced ${replaced.joinToString(",")}") +
            if (reused) " (unchanged since the last launch)" else ""
    }

    /** Where the fields we read or patch live in a PE image, or null when it is not a .NET assembly. */
    fun peInfo(data: ByteArray): Pe? {
        if (data.size < 0x40 || data[0] != 'M'.code.toByte() || data[1] != 'Z'.code.toByte()) return null
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val pe = b.getInt(0x3C)
        if (pe < 0 || data.size < pe + 24 || b.getInt(pe) != 0x00004550) return null
        val machine = b.getShort(pe + 4).toInt() and 0xFFFF
        val sections = b.getShort(pe + 6).toInt() and 0xFFFF
        val optSize = b.getShort(pe + 20).toInt() and 0xFFFF
        val opt = pe + 24
        if (data.size < opt + 2) return null
        val dirs = when (b.getShort(opt).toInt() and 0xFFFF) { 0x10B -> 96; 0x20B -> 112; else -> return null }
        if (optSize < dirs + 15 * 8 || data.size < opt + optSize) return null
        val rva = b.getInt(opt + dirs + 14 * 8)
        val size = b.getInt(opt + dirs + 14 * 8 + 4)
        if (rva == 0 || size == 0) return null
        fun offset(target: Int): Int? {
            var found: Int? = null
            for (i in 0 until sections) {
                val sec = opt + optSize + 40 * i
                if (data.size < sec + 40) return null
                val vsize = b.getInt(sec + 8).toLong() and 0xFFFFFFFFL
                val va = b.getInt(sec + 12).toLong() and 0xFFFFFFFFL
                val rawSize = b.getInt(sec + 16).toLong() and 0xFFFFFFFFL
                val raw = b.getInt(sec + 20).toLong() and 0xFFFFFFFFL
                val t = target.toLong() and 0xFFFFFFFFL
                if (t >= va && t < va + maxOf(vsize, rawSize)) found = (t - va + raw).toInt()
            }
            return found
        }
        val cli = offset(rva) ?: return null
        if (data.size < cli + 72) return null
        val flags = b.getInt(cli + 16)
        val fixups = b.getInt(cli + 56) != 0 || b.getInt(cli + 60) != 0
        val native = b.getInt(cli + 64)
        var r2r = false
        if (native != 0) {
            val at = offset(native)
            r2r = at != null && data.size >= at + 4 && data[at] == 'R'.code.toByte() && data[at + 1] == 'T'.code.toByte() &&
                data[at + 2] == 'R'.code.toByte() && data[at + 3] == 0.toByte()
        }
        return Pe(machine, pe + 4, flags, cli + 16, opt + dirs, fixups, cli + 64, r2r)
    }

    /** The image as plain IL for [machine] and a note, or null when the file can be linked as it is. */
    fun portable(data: ByteArray, machine: Int = ARM64): Pair<ByteArray, String>? {
        val info = peInfo(data) ?: return null
        val r2r = info.readyToRun && !info.vtableFixups
        if (info.flags and ILONLY == 0 && !r2r) throw MixedMode()
        val relabel = (info.machine == AMD64 || info.machine == ARM64) && info.machine != machine
        if (!relabel && !r2r) return null
        val out = data.copyOf()
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val notes = ArrayList<String>()
        if (relabel) {
            b.putShort(info.machineAt, machine.toShort())
            notes += "machine 0x%x -> 0x%x".format(info.machine, machine)
        }
        if (r2r) {
            b.putInt(info.flagsAt, (info.flags or ILONLY) and IL_LIBRARY.inv())
            b.putInt(info.nativeHeaderAt, 0); b.putInt(info.nativeHeaderAt + 4, 0)
            for (entry in intArrayOf(EXCEPTION_DIRECTORY, BASE_RELOCATIONS)) {
                b.putInt(info.directoriesAt + 8 * entry, 0); b.putInt(info.directoriesAt + 8 * entry + 4, 0)
            }
            notes += "ReadyToRun code dropped (plain IL)"
        }
        return out to notes.joinToString(", ")
    }

    /**
     * The native library name Steamworks.NET binds, from the composed assembly: `steam_api64` for the Windows build, `steam_api`
     * for the Linux one (Steamworks.NET's platform define picks the name and the callback packing together, 8 or 4 bytes).
     * Null when the file has neither (no Steamworks.NET). Plain byte search of the metadata string heap: the Windows build's
     * module reference "steam_api64" is a NUL-terminated string there, the Linux build's is "steam_api".
     */
    fun steamBinding(assembly: File): String? {
        if (!assembly.isFile) return null
        val data = assembly.readBytes()
        fun has(s: String): Boolean {
            val needle = s.toByteArray(Charsets.US_ASCII) + 0
            outer@ for (i in 0..data.size - needle.size) {
                for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
                return true
            }
            return false
        }
        return when { has("steam_api64") -> "steam_api64"; has("steam_api") -> "steam_api"; else -> null }
    }

    /** `data_<name>_windows_x86_64` (the depot Lanner installs) or `data_<name>_linuxbsd_x86_64` next to the pack. */
    fun dataDir(gameDir: File): Pair<String, File>? {
        val hits = gameDir.listFiles { f -> f.isDirectory && f.name.startsWith("data_") }.orEmpty().mapNotNull { dir ->
            listOf("_windows_x86_64", "_linuxbsd_x86_64").firstOrNull { dir.name.endsWith(it) }
                ?.let { dir.name.removePrefix("data_").removeSuffix(it) to dir }
        }
        return hits.singleOrNull()
    }

    private fun place(src: File, dst: File) {
        dst.delete()
        try { Files.createLink(dst.toPath(), src.toPath()) } catch (e: Exception) { src.copyTo(dst, overwrite = true) }
    }

    /** Names, sizes and times of everything that goes in: the launch folder is rebuilt only when this changes. */
    fun fingerprint(inputs: List<File>): String = inputs.flatMap { dir ->
        if (dir.isDirectory) dir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name } else listOf(dir).filter { it.isFile }
    }.joinToString("\n") { "${it.absolutePath}|${it.length()}|${it.lastModified()}" }.hashCode().toString(16)

    /**
     * @param kit the kit folder (runtime library, framework assemblies, GodotSharp.dll)
     * @param aot a folder of `<Assembly>.dll.so` images, or null
     * @param natives native libraries to place, as (file, name in the folder)
     * @param managed managed assemblies that REPLACE the game's own of that name, as (file, name in the folder): squad D3's
     *   Linux build of Steamworks.NET (4-byte callback packing, binds `steam_api`; the Windows depot's copy packs to 8
     *   and would misread what the shim delivers). The game must have an assembly of that name, else this refuses.
     * @param properties extra `key=value` runtime properties, after the game's own
     * @param hooks further startup hooks of ours (assembly names), named after the pre-init, each only when the kit carries it
     */
    fun compose(gameDir: File, kit: File, out: File, aot: File? = null, natives: List<Pair<File, String>> = emptyList(),
                properties: Map<String, String> = emptyMap(), machine: Int = ARM64,
                managed: List<Pair<File, String>> = emptyList(), hooks: List<String> = emptyList()): Report {
        val (assembly, source) = dataDir(gameDir) ?: throw IllegalStateException("no data_<name>_<platform>_x86_64 folder in $gameDir")
        val stamp = File(out, ".direct-inputs")
        val mark = fingerprint(listOfNotNull(kit, source, aot) + natives.map { it.first } + managed.map { it.first }) + "|" + properties.hashCode() + "|" + machine +
            if (hooks.isEmpty()) "" else "|" + hooks.joinToString(":")
        if (stamp.isFile && stamp.readText() == mark && File(out, "$assembly.dll").isFile) {
            val names = out.list().orEmpty().toSet()
            return Report(assembly, 0, emptyList(), emptyMap(), emptyList(), names.filter { it.endsWith(".dll.so") },
                natives.map { it.second }, reused = true)
        }
        out.deleteRecursively()
        if (!out.mkdirs()) throw IllegalStateException("cannot create $out")
        val kitFiles = kit.listFiles { f -> f.isFile && f.name != "kit.json" }.orEmpty().sortedBy { it.name }
        if (kitFiles.none { it.name == "GodotSharp.dll" }) throw IllegalStateException("the kit in $kit has no GodotSharp.dll")
        for (f in kitFiles) place(f, File(out, f.name))
        val kitNames = kitFiles.mapTo(HashSet()) { it.name.lowercase() }
        val taken = ArrayList<String>()
        val patched = LinkedHashMap<String, String>()
        val mixed = ArrayList<String>()
        val props = LinkedHashMap<String, String>()
        val override = managed.associateBy({ it.second.lowercase() }, { it.first }).toMutableMap()
        val replaced = ArrayList<String>()
        for (f in source.listFiles { f -> f.isFile }.orEmpty().sortedBy { it.name }) {
            val low = f.name.lowercase()
            if (low == "${assembly.lowercase()}.runtimeconfig.json") { props.putAll(configProperties(f.readText())); continue }
            if (low in ENGINE_ASSEMBLIES || low in kitNames || !(low.endsWith(".dll") || low.endsWith(".exe"))) continue
            val replacement = override.remove(low)
            if (replacement != null) replaced += f.name
            val data = (replacement ?: f).readBytes()
            if (peInfo(data) == null) {
                if (replacement != null) throw IllegalStateException("${replacement.name} is not a .NET assembly")
                continue
            }
            val fixed = try { portable(data, machine) } catch (e: MixedMode) {
                if (low == "${assembly.lowercase()}.dll") throw IllegalStateException("${f.name} is a mixed-mode assembly")
                mixed += f.name
                continue
            }
            if (fixed == null) place(replacement ?: f, File(out, f.name)) else { File(out, f.name).writeBytes(fixed.first); patched[f.name] = fixed.second }
            taken += f.name
        }
        if (override.isNotEmpty()) throw IllegalStateException("the game has no ${override.keys.joinToString()} in $source to replace")
        if (!File(out, "$assembly.dll").isFile) throw IllegalStateException("$assembly.dll was not found in $source")
        val present = out.list().orEmpty().mapTo(HashSet()) { it.lowercase() }
        val images = ArrayList<String>()
        for (f in aot?.listFiles { f -> f.isFile && f.name.lowercase().endsWith(".dll.so") }.orEmpty().sortedBy { it.name }) {
            if (f.name.lowercase().removeSuffix(".so") !in present) continue
            place(f, File(out, f.name))
            images += f.name
        }
        for ((file, name) in natives) place(file, File(out, name))
        props.putAll(properties)
        if ("${PREINIT.lowercase()}.dll" in kitNames && "STARTUP_HOOKS" !in props) props["STARTUP_HOOKS"] = PREINIT
        for (hook in hooks) {
            val named = props["STARTUP_HOOKS"].orEmpty().split(':').filter { it.isNotEmpty() }
            if ("${hook.lowercase()}.dll" in kitNames && hook !in named) props["STARTUP_HOOKS"] = (named + hook).joinToString(":")
        }
        File(out, "direct.properties").writeText(buildString {
            append("# Lanner Direct: handed to the .NET runtime at start (DirectCompose)\n")
            for ((k, v) in props.toSortedMap()) append(k).append('=').append(v).append('\n')
        })
        writeManifest(out, kitNames, replaced)
        stamp.writeText(mark)
        return Report(assembly, kitFiles.size, taken, patched, mixed, images, natives.map { it.second }, reused = false, replaced = replaced)
    }

    const val MANIFEST = "direct-assemblies.json"

    /**
     * `direct-assemblies.json` in the launch folder: every managed assembly the runtime will load, with its sha256 and where it
     * came from (`kit`: Direct's runtime pack and the stock GodotSharp.dll, which always win over the game's files of the same
     * name; `override`: a `managed=` replacement such as the Linux Steamworks.NET; `game`: the game's own, made portable). Ahead-of-time
     * images are only valid for byte-identical inputs, so the AOT tool (tools/direct/aot/mono_aot.py) compiles against exactly this list.
     */
    internal fun writeManifest(out: File, kitNames: Set<String>, replaced: List<String>) {
        val replacedLow = replaced.map { it.lowercase() }.toSet()
        val rows = out.listFiles { f -> f.isFile && f.name.lowercase().endsWith(".dll") }.orEmpty().sortedBy { it.name }.joinToString(",\n") { f ->
            val src = when { f.name.lowercase() in replacedLow -> "override"; f.name.lowercase() in kitNames -> "kit"; else -> "game" }
            """    {"name": "${f.name}", "sha256": "${DirectManaged.sha256(f)}", "size": ${f.length()}, "source": "$src"}"""
        }
        File(out, MANIFEST).writeText("{\n  \"format\": 1,\n  \"assemblies\": [\n$rows\n  ]\n}\n")
    }

    /** `runtimeOptions.configProperties` of a runtimeconfig.json, as strings; no JSON library so this stays plain JVM. */
    internal fun configProperties(json: String): Map<String, String> {
        val start = json.indexOf("\"configProperties\"")
        if (start < 0) return emptyMap()
        val open = json.indexOf('{', start)
        val close = json.indexOf('}', open)
        if (open < 0 || close < 0) return emptyMap()
        val out = LinkedHashMap<String, String>()
        Regex("\"([^\"]+)\"\\s*:\\s*(\"[^\"]*\"|[^,}\\s]+)").findAll(json.substring(open + 1, close)).forEach {
            out[it.groupValues[1]] = it.groupValues[2].trim('"')
        }
        return out
    }
}
