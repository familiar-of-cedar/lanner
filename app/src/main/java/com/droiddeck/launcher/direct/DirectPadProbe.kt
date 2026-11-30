package com.droiddeck.launcher.direct

import java.io.File

/**
 * The press-to-screen probe for Lanner Direct (docs/direct/input-2.md, section "Latency probe"): the parts that need no
 * engine and no Android view, so they are unit tested. The container path's probe (`AgentLatency`) cannot see a Direct game:
 * it injects into the container session's pad and reads frames in Lanner's compositor, and Direct has neither.
 *
 * How it works. `droiddeckctl`/the bench calls the agent provider's `direct-latency` method in the app's main process
 * (Debugging tools must be on, as for `latency`). That sends an in-app broadcast to the `:direct` process, where
 * `DirectPadProbeRunner` (src/direct) does, per press:
 *
 *  1. copies the watched region of the game's surface a few times (PixelCopy of the SurfaceView, so Lanner's on-screen pad is
 *     not in the picture) to learn how much it changes by itself;
 *  2. takes `System.nanoTime()` (CLOCK_MONOTONIC, the clock of the engine's log, of `MotionEvent.getEventTimeNanos()` and of
 *     `dumpsys SurfaceFlinger --latency`) and hands one pad edge to `DirectPad.probe`, i.e. to the same engine calls a touch on
 *     the on-screen pad ends in, and logs `DirectProbe: press ...`;
 *  3. copies the region again and again until it differs from the still picture by more than the noise.
 *
 * A row therefore says: the game QUEUED a changed frame between `lastSameNs` (the start of the last copy that still showed the
 * old picture) and `changeNs` (the end of the first copy that showed a new one). It does not say when that frame reached
 * the panel; the bench adds that from SurfaceFlinger's own present times for the same layer (tools/bench/direct_fight.py).
 */
object DirectPadProbe {
    const val TAG = "DirectProbe"
    /** Appended to the package name: the action of the in-app broadcast (sent with setPackage, received not-exported). */
    const val ACTION_SUFFIX = ".direct.PAD_PROBE"
    const val EXTRA_ID = "id"
    const val EXTRA_INPUTS = "inputs"
    const val EXTRA_COUNT = "count"
    const val EXTRA_GAP_MS = "gapMs"
    const val EXTRA_HOLD_MS = "holdMs"
    const val EXTRA_WATCH_MS = "watchMs"
    const val EXTRA_REGION = "region"
    const val EXTRA_FIRST = "first"
    const val MAX_COUNT = 20
    /** The copy is scaled down to at most this many pixels a side: enough to see a focus move, cheap enough to repeat every few ms. */
    const val SAMPLE_SIDE = 64

    /** One pad input in DirectPad's terms: a raw button of Godot's default Android mapping, or a d-pad direction (hat). */
    data class PadInput(val name: String, val button: Int?, val hatX: Int = 0, val hatY: Int = 0)

    private val BUTTONS = mapOf("a" to 0, "b" to 1, "x" to 2, "y" to 3, "select" to 4, "back" to 4, "start" to 6,
        "l3" to 7, "r3" to 8, "lb" to 9, "rb" to 10)
    private val HATS = mapOf("left" to (-1 to 0), "right" to (1 to 0), "up" to (0 to -1), "down" to (0 to 1))

    /** `pad:down`, `pad:a`, ...: the same spelling `droiddeckctl latency --input` takes. Only pad inputs: touch needs no probe hook. */
    fun input(spec: String): PadInput {
        val name = spec.trim().lowercase().removePrefix("pad:")
        BUTTONS[name]?.let { return PadInput("pad:$name", it) }
        HATS[name]?.let { return PadInput("pad:$name", null, it.first, it.second) }
        throw IllegalArgumentException("'$spec' is not a pad input: pad: followed by one of ${(HATS.keys + BUTTONS.keys).joinToString(", ")}")
    }

    class Request(val id: String, val inputs: List<PadInput>, val count: Int, val gapMs: Long, val holdMs: Long, val watchMs: Long,
                  /** x, y, width, height of the watched region in 1/10000 of the game picture */
                  val region: IntArray, val first: Int)

    /** Validates and clamps a request; throws IllegalArgumentException with a message for the caller. */
    fun request(id: String, inputs: Array<String>?, count: Int, gapMs: Long, holdMs: Long, watchMs: Long, region: IntArray?, first: Int): Request {
        require(validId(id)) { "the request id is not a UUID" }
        val parsed = inputs.orEmpty().map(::input)
        require(parsed.isNotEmpty()) { "inputs is required: one or more pad inputs (pad:down, pad:up, ...)" }
        require(region != null && region.size == 4 && region.all { it in 0..10_000 } && region[2] > 0 && region[3] > 0 &&
            region[0] + region[2] <= 10_001 && region[1] + region[3] <= 10_001) {
            "region is required: x, y, width, height as fractions of the game picture, inside it"
        }
        return Request(id, parsed, count.coerceIn(1, MAX_COUNT), gapMs.coerceIn(100, 5_000), holdMs.coerceIn(10, 1_000),
            watchMs.coerceIn(100, 3_000), region!!.copyOf(), first.coerceAtLeast(0))
    }

    fun validId(id: String) = id.length == 36 && id.all { it == '-' || it in '0'..'9' || it in 'a'..'f' }

    /** The region in pixels of a [width] x [height] surface: left, top, right, bottom; never empty, never outside. */
    fun regionRect(region: IntArray, width: Int, height: Int): IntArray {
        val left = (region[0].toLong() * width / 10_000).toInt().coerceIn(0, maxOf(0, width - 1))
        val top = (region[1].toLong() * height / 10_000).toInt().coerceIn(0, maxOf(0, height - 1))
        val right = ((region[0].toLong() + region[2]) * width / 10_000).toInt().coerceIn(left + 1, maxOf(left + 1, width))
        val bottom = ((region[1].toLong() + region[3]) * height / 10_000).toInt().coerceIn(top + 1, maxOf(top + 1, height))
        return intArrayOf(left, top, right, bottom)
    }

    /** The size of the scaled copy of a [width] x [height] region: the longer side at most [SAMPLE_SIDE], the shape kept. */
    fun sampleSize(width: Int, height: Int): Pair<Int, Int> {
        val w = maxOf(1, width)
        val h = maxOf(1, height)
        val longer = maxOf(w, h)
        if (longer <= SAMPLE_SIDE) return w to h
        return maxOf(1, w * SAMPLE_SIDE / longer) to maxOf(1, h * SAMPLE_SIDE / longer)
    }

    /** Mean absolute brightness difference of two ARGB pictures of the same size, in 1/16 of an 8-bit step. */
    fun difference(a: IntArray, b: IntArray): Int {
        require(a.size == b.size && a.isNotEmpty()) { "pictures differ in size" }
        var sum = 0L
        for (i in a.indices) sum += kotlin.math.abs(luma(a[i]) - luma(b[i]))
        return (sum * 16 / a.size).toInt()
    }

    private fun luma(argb: Int): Int = (((argb shr 16) and 0xff) * 77 + ((argb shr 8) and 0xff) * 150 + (argb and 0xff) * 29) shr 8

    /**
     * Decides when the picture has changed. The first [calibration] pictures are the still state: the first is the reference
     * and the largest difference among them is the noise (an animated background, dithering). A later picture has changed
     * when it differs from the reference by more than three times the noise and by at least [floor].
     */
    class Detector(private val calibration: Int = 4, private val floor: Int = 24) {
        private var reference: IntArray? = null
        private var seen = 0
        var noise = 0; private set
        var delta = 0; private set
        val ready get() = seen >= calibration
        val threshold get() = maxOf(floor, noise * 3)

        fun calibrate(picture: IntArray) {
            val ref = reference
            if (ref == null) reference = picture.copyOf() else noise = maxOf(noise, difference(ref, picture))
            seen++
        }

        fun changed(picture: IntArray): Boolean {
            delta = difference(checkNotNull(reference) { "not calibrated" }, picture)
            return delta > threshold
        }
    }

    /** Times are System.nanoTime(); 0 = not reached. */
    data class Row(val input: String, val status: String, val eventNs: Long, val injectedNs: Long, val lastSameNs: Long,
                   val changeNs: Long, val samples: Int, val noise: Int, val delta: Int)

    const val STATUS_OK = "ok"
    const val STATUS_NO_CHANGE = "no-change"
    const val STATUS_UNREADABLE = "unreadable"
    const val STATUS_NOT_CONNECTED = "pad-not-connected"

    fun rowJson(row: Row): String {
        fun us(at: Long) = if (at > 0) ((at - row.eventNs) / 1000).toString() else "null"
        return "{\"input\":\"${row.input}\",\"status\":\"${row.status}\",\"eventNs\":${row.eventNs},\"injectUs\":${us(row.injectedNs)}," +
            "\"lastSameUs\":${us(row.lastSameNs)},\"changeUs\":${us(row.changeNs)},\"samples\":${row.samples}," +
            "\"noise\":${row.noise},\"delta\":${row.delta}}"
    }

    /** The whole answer of one request, as the `:direct` process writes it for the main process to hand back. */
    fun resultJson(rows: List<Row>, next: Int, sampleWidth: Int, sampleHeight: Int, error: String? = null): String {
        val head = if (error == null) "\"ok\":true" else "\"ok\":false,\"error\":{\"code\":\"DIRECT_PROBE_FAILED\",\"message\":\"${error.replace("\\", "\\\\").replace("\"", "'")}\"}"
        return "{$head,\"command\":\"direct-latency\",\"clock\":\"CLOCK_MONOTONIC\",\"sample\":[$sampleWidth,$sampleHeight],\"next\":$next," +
            "\"rows\":[${rows.joinToString(",", transform = ::rowJson)}]}"
    }

    fun folder(filesDir: File) = File(filesDir, "direct/probe")
    fun resultFile(filesDir: File, id: String) = File(folder(filesDir), "$id.json")
    /** Written by the engine process the moment it takes a request, so the caller can tell "no Direct game" from "still measuring". */
    fun acceptedFile(filesDir: File, id: String) = File(folder(filesDir), "$id.accepted")

    /** How long the caller waits for the whole answer: every press may use its gap, the calibration, the watch time and the hold. */
    fun timeoutMs(request: Request): Long = 3_000 + request.count.toLong() * (request.gapMs + 17 + 400 + request.watchMs + request.holdMs)
}
