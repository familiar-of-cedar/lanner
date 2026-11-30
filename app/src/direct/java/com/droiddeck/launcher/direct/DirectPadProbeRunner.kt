package com.droiddeck.launcher.direct

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * The engine-process half of the Direct press-to-screen probe (DirectPadProbe has the description and the tested parts):
 * takes requests from the app's main process, presses the pad through [DirectPad.probe] and watches the game's own surface.
 * Nothing here runs unless a request arrives, and a request can only come from this app (not-exported receiver) after the
 * agent provider has checked that Debugging tools are on.
 */
class DirectPadProbeRunner(private val context: Context, private val pad: DirectPad, private val surface: () -> SurfaceView?) {
    private val copies = HandlerThread("direct-probe-copy").apply { start() }
    private val handler = Handler(copies.looper)
    private val busy = AtomicBoolean()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val id = intent.getStringExtra(DirectPadProbe.EXTRA_ID).orEmpty()
            if (!DirectPadProbe.validId(id)) return
            val files = context.filesDir
            runCatching { DirectPadProbe.folder(files).mkdirs(); DirectPadProbe.acceptedFile(files, id).writeText("") }
            val request = try {
                DirectPadProbe.request(id, intent.getStringArrayExtra(DirectPadProbe.EXTRA_INPUTS), intent.getIntExtra(DirectPadProbe.EXTRA_COUNT, 10),
                    intent.getLongExtra(DirectPadProbe.EXTRA_GAP_MS, 400), intent.getLongExtra(DirectPadProbe.EXTRA_HOLD_MS, 60),
                    intent.getLongExtra(DirectPadProbe.EXTRA_WATCH_MS, 1_600), intent.getIntArrayExtra(DirectPadProbe.EXTRA_REGION),
                    intent.getIntExtra(DirectPadProbe.EXTRA_FIRST, 0))
            } catch (e: IllegalArgumentException) {
                write(files, id, DirectPadProbe.resultJson(emptyList(), 0, 0, 0, e.message)); return
            }
            if (!busy.compareAndSet(false, true)) {
                write(files, id, DirectPadProbe.resultJson(emptyList(), request.first, 0, 0, "another probe request is still running")); return
            }
            Thread({
                try {
                    write(files, id, runCatching { measure(request) }.getOrElse {
                        Log.w(DirectPadProbe.TAG, "probe failed", it)
                        DirectPadProbe.resultJson(emptyList(), request.first, 0, 0, it.message ?: it.javaClass.simpleName)
                    })
                } finally {
                    busy.set(false)
                }
            }, "direct-probe").start()
        }
    }

    fun register() {
        ContextCompat.registerReceiver(context, receiver, IntentFilter(context.packageName + DirectPadProbe.ACTION_SUFFIX), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun unregister() {
        runCatching { context.unregisterReceiver(receiver) }
        copies.quitSafely()
    }

    private fun write(files: File, id: String, json: String) {
        runCatching {
            val out = DirectPadProbe.resultFile(files, id)
            val tmp = File(out.path + ".tmp")
            tmp.writeText(json)
            tmp.renameTo(out)
        }.onFailure { Log.w(DirectPadProbe.TAG, "could not write the answer", it) }
    }

    private fun measure(request: DirectPadProbe.Request): String {
        val view = surface() ?: return DirectPadProbe.resultJson(emptyList(), request.first, 0, 0, "the game's surface was not found")
        if (view.width <= 0 || view.height <= 0 || !view.holder.surface.isValid) {
            return DirectPadProbe.resultJson(emptyList(), request.first, 0, 0, "the game's surface is not ready")
        }
        val r = DirectPadProbe.regionRect(request.region, view.width, view.height)
        val rect = Rect(r[0], r[1], r[2], r[3])
        val (w, h) = DirectPadProbe.sampleSize(rect.width(), rect.height())
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(w * h)
        val rows = ArrayList<DirectPadProbe.Row>()
        Log.i(DirectPadProbe.TAG, "request ${request.id}: ${request.count} presses of ${request.inputs.joinToString { it.name }}, region $rect of ${view.width}x${view.height}, copies ${w}x$h")
        for (n in 0 until request.count) {
            Thread.sleep(request.gapMs + Random.nextLong(0, 17))
            val input = request.inputs[(request.first + n) % request.inputs.size]
            val detector = DirectPadProbe.Detector()
            var readable = true
            while (readable && !detector.ready) { readable = copy(view, rect, bitmap, pixels); if (readable) detector.calibrate(pixels) }
            if (!readable) { rows += DirectPadProbe.Row(input.name, DirectPadProbe.STATUS_UNREADABLE, System.nanoTime(), 0, 0, 0, 0, detector.noise, 0); continue }
            val eventNs = System.nanoTime()
            if (!pad.probe(input, true, eventNs)) {
                rows += DirectPadProbe.Row(input.name, DirectPadProbe.STATUS_NOT_CONNECTED, eventNs, 0, 0, 0, 0, detector.noise, 0); continue
            }
            val injectedNs = System.nanoTime()
            Log.i(DirectPadProbe.TAG, "press id=${request.id} n=$n input=${input.name} t=$eventNs")
            var lastSame = eventNs
            var change = 0L
            var samples = 0
            var status = DirectPadProbe.STATUS_NO_CHANGE
            val deadline = eventNs + request.watchMs * 1_000_000
            while (System.nanoTime() < deadline) {
                val asked = System.nanoTime()
                if (!copy(view, rect, bitmap, pixels)) { status = DirectPadProbe.STATUS_UNREADABLE; break }
                val done = System.nanoTime()
                samples++
                if (detector.changed(pixels)) { change = done; status = DirectPadProbe.STATUS_OK; break }
                lastSame = asked
            }
            val held = (System.nanoTime() - eventNs) / 1_000_000
            if (held < request.holdMs) Thread.sleep(request.holdMs - held)
            pad.probe(input, false, System.nanoTime())
            Log.i(DirectPadProbe.TAG, "result id=${request.id} n=$n input=${input.name} status=$status change=${if (change > 0) (change - eventNs) / 1000 else -1}us samples=$samples noise=${detector.noise} delta=${detector.delta}")
            rows += DirectPadProbe.Row(input.name, status, eventNs, injectedNs, if (change > 0) lastSame else 0, change, samples, detector.noise, detector.delta)
        }
        bitmap.recycle()
        return DirectPadProbe.resultJson(rows, (request.first + request.count) % request.inputs.size, w, h)
    }

    /** One scaled copy of the region of the game's newest queued frame into [pixels]; false when the surface could not be read. */
    private fun copy(view: SurfaceView, rect: Rect, bitmap: Bitmap, pixels: IntArray): Boolean {
        val done = CountDownLatch(1)
        var result = PixelCopy.ERROR_UNKNOWN
        try {
            PixelCopy.request(view, rect, bitmap, { code -> result = code; done.countDown() }, handler)
        } catch (e: IllegalArgumentException) {
            return false
        }
        if (!done.await(500, TimeUnit.MILLISECONDS) || result != PixelCopy.SUCCESS) return false
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return true
    }
}
