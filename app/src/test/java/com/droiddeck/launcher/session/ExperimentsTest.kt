package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ExperimentsTest {
    private lateinit var context: Context
    private lateinit var guest: File
    private val deviceMemory = Experiments.totalMemory

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("experiments", Context.MODE_PRIVATE).edit().clear().commit()
        guest = File(LinuxRuntime.rootDir(context), "root/.config/droiddeck/game-environment.json")
        File(context.filesDir, "game-environment.json").delete()
        Experiments.endSession()
    }

    @After fun tearDown() {
        context.getSharedPreferences("experiments", Context.MODE_PRIVATE).edit().clear().commit()
        Experiments.endSession()
        Experiments.totalMemory = deviceMemory
    }

    private fun shared() = JSONObject(guest.readText()).getJSONObject("shared")

    @Test fun everySwitchSetsItsOwnVariableOnlyWhenOn() {
        val expected = mapOf(
            "godot-render" to "DROIDDECK_EXP_GODOT_RENDER", "warmup" to "DROIDDECK_EXP_WARMUP",
            "all" to "DROIDDECK_EXP_ALL", "compat-quiet" to "DROIDDECK_EXP_COMPAT_QUIET",
            "memory" to "DROIDDECK_EXP_MEMORY", "adpf-all" to "DROIDDECK_EXP_ADPF_ALL",
            "two-frames" to "DROIDDECK_EXP_TWO_FRAMES", "layer-fence" to "DROIDDECK_EXP_LAYER_FENCE",
            "sched" to "DROIDDECK_EXP_SCHED", "one-limiter" to "DROIDDECK_EXP_ONE_LIMITER",
            "native-hz" to "DROIDDECK_EXP_NATIVE_HZ", "quick-tap" to "DROIDDECK_EXP_QUICK_TAP",
            "fex-codegen" to "DROIDDECK_EXP_FEX_CODEGEN",
            "fex-memcpy-tso" to "DROIDDECK_EXP_FEX_MEMCPY_TSO", "fex-vector-tso" to "DROIDDECK_EXP_FEX_VECTOR_TSO",
            "fex-tso" to "DROIDDECK_EXP_FEX_TSO", "fex-fast" to "DROIDDECK_EXP_FEX_FAST",
            "dotnet-trace" to "DROIDDECK_EXP_DOTNET_TRACE", "dotnet-gen0" to "DROIDDECK_EXP_DOTNET_GEN0",
            "dotnet-gc-stock" to "DROIDDECK_EXP_DOTNET_GC_STOCK",
            "fex-kestrel" to "DROIDDECK_EXP_FEX_KESTREL", "fex-stats" to "DROIDDECK_EXP_FEX_STATS",
            "wayland-present" to "DROIDDECK_EXP_WAYLAND_PRESENT",
            "vk-count" to "DROIDDECK_EXP_VK_COUNT",
            "native-inventory" to "DROIDDECK_EXP_NATIVE_INVENTORY",
            "free-memory" to "DROIDDECK_EXP_FREE_MEMORY",
            "hybris-index" to "DROIDDECK_EXP_HYBRIS_INDEX",
            "fex-l1" to "DROIDDECK_EXP_FEX_L1",
            "hybris-index-session" to "DROIDDECK_EXP_HYBRIS_INDEX_SESSION",
            "native-engine" to "DROIDDECK_EXP_NATIVE_ENGINE",
            "dxvk-arm64ec" to "DROIDDECK_EXP_DXVK_ARM64EC",
            "composite-timing" to "DROIDDECK_EXP_COMPOSITE_TIMING",
            "dotnet-r2r" to "DROIDDECK_EXP_DOTNET_R2R",
            "fex-code-buffer" to "DROIDDECK_EXP_FEX_CODE_BUFFER",
            "fex-sample" to "DROIDDECK_EXP_FEX_SAMPLE",
            "dotnet-r2r-generics" to "DROIDDECK_EXP_DOTNET_R2R_GENERICS",
            "dotnet-r2r-bubble" to "DROIDDECK_EXP_DOTNET_R2R_BUBBLE",
            "fps-30" to "DROIDDECK_EXP_FPS_30",
            "webhelper-trim" to "DROIDDECK_EXP_WEBHELPER_TRIM",
            "fex-smaps" to "DROIDDECK_EXP_FEX_SMAPS",
            "godot-verbose" to "DROIDDECK_EXP_GODOT_VERBOSE",
            "tex-astc" to "DROIDDECK_EXP_TEX_ASTC",
            "tex-half" to "DROIDDECK_EXP_TEX_HALF",
            "fex-trim" to "DROIDDECK_EXP_FEX_TRIM",
            "fex-cache-keep" to "DROIDDECK_EXP_FEX_CACHE_KEEP",
            "pe-align" to "DROIDDECK_EXP_PE_ALIGN",
            "vk-blocks-64" to "DROIDDECK_EXP_VK_BLOCKS_64",
            "native-r2r" to "DROIDDECK_EXP_NATIVE_R2R",
            "godot-render-thread" to "DROIDDECK_EXP_GODOT_RENDER_THREAD",
            "present-dmabuf" to "DROIDDECK_EXP_PRESENT_DMABUF",
            "bridge-default" to "DROIDDECK_EXP_BRIDGE_DEFAULT",
            "pad-idle-reports" to "DROIDDECK_EXP_PAD_IDLE_REPORTS",
            "hints-idle" to "DROIDDECK_EXP_HINTS_IDLE",
            "zram-game-late" to "DROIDDECK_EXP_ZRAM_GAME_LATE",
            "spine-pooled" to "DROIDDECK_EXP_SPINE_POOLED",
            "free-memory-late" to "DROIDDECK_EXP_FREE_MEMORY_LATE",
        )
        assertEquals(expected.keys.toList(), Experiments.ids)
        assertEquals(Experiments.ids.toSet(), (Experiments.toggles + Experiments.present + Experiments.fexOrder).map { it.id }.toSet())
        Experiments.set(context, emptySet())
        for ((id, name) in expected) {
            Experiments.setOne(context, id, true)
            assertEquals(mapOf(name to "1"), Experiments.env(Experiments.enabled(context)))
            assertEquals("1", shared().getString(name))
            Experiments.setOne(context, id, false)
            assertEquals(emptyMap<String, String>(), Experiments.env(Experiments.enabled(context)))
            assertFalse(shared().has(name))
        }
    }

    @Test fun aFreshInstallTurnsEverythingOnButLayerFenceAndTheFrameCap() {
        val everything = setOf("godot-render", "warmup", "all", "compat-quiet", "memory", "adpf-all", "two-frames",
            "one-limiter", "native-hz", "quick-tap", "fex-codegen", "fex-fast", "fex-stats", "free-memory")
        assertEquals(everything, Experiments.defaults)
        assertEquals(everything, Experiments.enabled(context))
        assertEquals(1, Experiments.presentMode(Experiments.enabled(context)))
        assertEquals("godot-render,warmup,all,compat-quiet,memory,adpf-all,two-frames,one-limiter,native-hz,quick-tap,fex-codegen,fex-fast,fex-stats,free-memory",
            Experiments.line(Experiments.enabled(context)))
        GameEnvironmentStore.publish(context)
        assertEquals(everything.map { Experiments.envName(it) }.toSet(),
            shared().keys().asSequence().filter { it.startsWith("DROIDDECK_EXP_") }.toSet())
        Experiments.set(context, setOf(Experiments.SCHED))
        Experiments.set(context, Experiments.defaults)
        assertEquals(everything, Experiments.enabled(context))
    }

    @Test fun resetToBaselinePublishesMainsEnvironment() {
        Experiments.set(context, emptySet())
        assertEquals(emptySet<String>(), Experiments.enabled(context))
        assertEquals("none", Experiments.line(Experiments.enabled(context)))
        assertEquals(0, Experiments.presentMode(Experiments.enabled(context)))
        GameEnvironmentStore.publish(context)
        val published = shared()
        val names = published.keys().asSequence().toSet()
        assertTrue(names.none { it.startsWith("DROIDDECK_EXP_") })
        val main = GameEnvironment.defaults(SessionPrefs.fexPreset(context), SessionPrefs.forceSsbs(context))
        assertEquals(main.keys, names)
        main.forEach { (name, value) -> assertEquals(value, if (published.isNull(name)) null else published.getString(name)) }
    }

    @Test fun eachGroupKeepsAtMostOneOn() {
        Experiments.set(context, emptySet())
        Experiments.setOne(context, Experiments.TWO_FRAMES, true)
        Experiments.setOne(context, Experiments.LAYER_FENCE, true)
        assertEquals(setOf(Experiments.LAYER_FENCE), Experiments.enabled(context))
        assertEquals(2, Experiments.presentMode(Experiments.enabled(context)))
        Experiments.setOne(context, Experiments.FEX_TSO, true)
        Experiments.setOne(context, Experiments.FEX_FAST, true)
        Experiments.setOne(context, Experiments.WARMUP, true)
        assertEquals(setOf(Experiments.LAYER_FENCE, Experiments.FEX_FAST, Experiments.WARMUP), Experiments.enabled(context))
        assertEquals("warmup,layer-fence,fex-fast", Experiments.line(Experiments.enabled(context)))
    }

    @Test fun buildTxtNamesTheSessionsExperiments() {
        Experiments.set(context, emptySet())
        assertTrue(com.droiddeck.launcher.telemetry.BuildInfo.text(context).lines().contains("experiments_at_session_start: none"))
        Experiments.setOne(context, Experiments.WARMUP, true)
        Experiments.setOne(context, Experiments.FEX_FAST, true)
        Experiments.beginSession(context)
        assertTrue(com.droiddeck.launcher.telemetry.BuildInfo.text(context).lines().contains("experiments_at_session_start: warmup,fex-fast"))
    }

    @Test fun eachLaunchRecordsTheSwitchesInEffect() {
        val fields = { line: String -> com.droiddeck.launcher.telemetry.FrameLogComponent.experimentsFields(line) }
        assertEquals(mapOf("on" to "none"), fields("droiddeck-game-env: experiments: none"))
        assertEquals(mapOf("on" to "two-frames,fex-fast", "pending" to "two-frames off, memory(app) on"),
            fields("droiddeck-game-env: experiments: two-frames,fex-fast; saved but needs a new session: two-frames off, memory(app) on"))
    }

    @Test fun theSessionKeepsTheSwitchesItStartedWith() {
        Experiments.set(context, emptySet())
        Experiments.setOne(context, Experiments.MEMORY, true)
        assertEquals(setOf(Experiments.MEMORY), Experiments.beginSession(context))
        Experiments.setOne(context, Experiments.MEMORY, false)
        assertTrue(Experiments.on(context, Experiments.MEMORY))
        Experiments.endSession()
        assertFalse(Experiments.on(context, Experiments.MEMORY))
    }

    private val gb = 1L shl 30

    @Test fun eightGigabytesOrLessTurnsPeAlignOn() {
        assertEquals(setOf(Experiments.PE_ALIGN), Experiments.byDevice(7_752_904L * 1024))
        assertEquals(setOf(Experiments.PE_ALIGN), Experiments.byDevice(8 * gb))
        assertEquals(setOf(Experiments.PE_ALIGN), Experiments.byDevice(4 * gb))
        assertEquals(emptySet<String>(), Experiments.byDevice(8 * gb + 1))
        assertEquals(emptySet<String>(), Experiments.byDevice(11_600_000L * 1024))
        assertEquals(emptySet<String>(), Experiments.byDevice(0))
        assertEquals(emptySet<String>(), Experiments.byDevice(-1))
    }

    @Test fun theDeviceRuleAddsToASavedSetAndASavedChoiceWinsBothWays() {
        val saved = setOf(Experiments.WARMUP, Experiments.SCHED)
        assertEquals(Experiments.defaults + Experiments.PE_ALIGN, Experiments.resolve(null, emptySet(), 7 * gb))
        assertEquals(saved + Experiments.PE_ALIGN, Experiments.resolve(saved, emptySet(), 7 * gb))
        assertEquals(saved, Experiments.resolve(saved, setOf(Experiments.PE_ALIGN), 7 * gb))
        assertEquals(saved, Experiments.resolve(saved, emptySet(), 12 * gb))
        assertEquals(Experiments.defaults, Experiments.resolve(null, emptySet(), 12 * gb))
        assertEquals(saved + Experiments.PE_ALIGN, Experiments.resolve(saved + Experiments.PE_ALIGN, emptySet(), 12 * gb))
        assertEquals(saved + Experiments.PE_ALIGN, Experiments.resolve(saved + Experiments.PE_ALIGN, setOf(Experiments.PE_ALIGN), 7 * gb))
    }

    @Test fun anInstallWithSavedSwitchesGetsPeAlignOnASmallDeviceUntilItIsSwitchedOff() {
        context.getSharedPreferences("experiments", Context.MODE_PRIVATE).edit()
            .putStringSet("on", setOf(Experiments.WARMUP)).commit()
        Experiments.totalMemory = { 7_752_904L * 1024 }
        assertEquals(setOf(Experiments.WARMUP, Experiments.PE_ALIGN), Experiments.enabled(context))
        assertEquals("warmup,pe-align", Experiments.line(Experiments.beginSession(context)))
        Experiments.endSession()
        GameEnvironmentStore.publish(context)
        assertEquals("1", shared().getString("DROIDDECK_EXP_PE_ALIGN"))

        Experiments.setOne(context, Experiments.SCHED, true)
        assertEquals(setOf(Experiments.WARMUP, Experiments.SCHED, Experiments.PE_ALIGN), Experiments.enabled(context))

        Experiments.setOne(context, Experiments.PE_ALIGN, false)
        assertEquals(setOf(Experiments.WARMUP, Experiments.SCHED), Experiments.enabled(context))
        assertFalse(shared().has("DROIDDECK_EXP_PE_ALIGN"))
        Experiments.setOne(context, Experiments.FPS_30, true)
        assertFalse(Experiments.PE_ALIGN in Experiments.enabled(context))

        Experiments.setOne(context, Experiments.PE_ALIGN, true)
        assertTrue(Experiments.PE_ALIGN in Experiments.enabled(context))
    }

    @Test fun aLargeDeviceKeepsItsSwitchesAsSaved() {
        Experiments.totalMemory = { 12 * gb }
        assertEquals(Experiments.defaults, Experiments.enabled(context))
        assertEquals(Experiments.defaults, Experiments.fresh(context))
        Experiments.set(context, setOf(Experiments.WARMUP))
        assertEquals(setOf(Experiments.WARMUP), Experiments.enabled(context))
        Experiments.setOne(context, Experiments.PE_ALIGN, true)
        assertEquals(setOf(Experiments.WARMUP, Experiments.PE_ALIGN), Experiments.enabled(context))
    }

    @Test fun onASmallDeviceResetIsAllOffAndTurnEverythingOnIncludesPeAlign() {
        Experiments.totalMemory = { 7 * gb }
        assertEquals(Experiments.defaults + Experiments.PE_ALIGN, Experiments.enabled(context))
        Experiments.set(context, emptySet())
        assertEquals(emptySet<String>(), Experiments.enabled(context))
        Experiments.set(context, Experiments.fresh(context))
        assertEquals(Experiments.defaults + Experiments.PE_ALIGN, Experiments.enabled(context))
    }
}
