package com.droiddeck.launcher.agent

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.droiddeck.launcher.direct.DirectPadProbe
import org.json.JSONObject
import java.util.UUID

/**
 * The `direct-latency` method: the press-to-screen probe for a Lanner Direct game (docs/direct/input-2.md). The game runs in
 * the app's `:direct` process; this runs in the main process, where the agent provider lives, and only carries the request
 * across (an in-app broadcast) and the answer back (a file in the app's own folder).
 *
 * `inputs` are pad inputs, as strings (`"pad:down"`) or as the `latency` method's objects (`{"type":"pad","button":"down"}`);
 * `region` is x, y, width, height as fractions of the game picture. Rows carry microseconds after the press; see DirectPadProbe.
 */
object AgentDirectLatency {
    private val lock = Any()

    fun handle(context: Context, request: JSONObject): JSONObject = synchronized(lock) {
        val id = UUID.randomUUID().toString()
        val inputs = request.optJSONArray("inputs")?.let { array ->
            Array(array.length()) { i ->
                val o = array.optJSONObject(i)
                if (o == null) array.optString(i) else "${o.optString("type")}:${o.optString("button")}"
            }
        }
        val region = request.optJSONArray("region")?.takeIf { it.length() == 4 }?.let { array ->
            IntArray(4) { (array.optDouble(it, -1.0) * 10_000).toInt() }
        }
        val parsed = try {
            DirectPadProbe.request(id, inputs, request.optInt("count", 10), request.optLong("gapMs", 400), request.optLong("holdMs", 60),
                request.optLong("watchMs", 1_600), region, request.optInt("first", 0))
        } catch (e: IllegalArgumentException) {
            throw AgentException("INVALID_INPUT", e.message ?: "invalid request")
        }
        if (!directRunning(context)) throw AgentException("DIRECT_NOT_RUNNING", "No Lanner Direct game is running (the ${context.packageName}:direct process does not exist)")
        val folder = DirectPadProbe.folder(context.filesDir)
        folder.mkdirs()
        folder.listFiles()?.forEach { it.delete() }
        val accepted = DirectPadProbe.acceptedFile(context.filesDir, id)
        val result = DirectPadProbe.resultFile(context.filesDir, id)
        context.sendBroadcast(Intent(context.packageName + DirectPadProbe.ACTION_SUFFIX).setPackage(context.packageName)
            .putExtra(DirectPadProbe.EXTRA_ID, id).putExtra(DirectPadProbe.EXTRA_INPUTS, parsed.inputs.map { it.name }.toTypedArray())
            .putExtra(DirectPadProbe.EXTRA_COUNT, parsed.count).putExtra(DirectPadProbe.EXTRA_GAP_MS, parsed.gapMs)
            .putExtra(DirectPadProbe.EXTRA_HOLD_MS, parsed.holdMs).putExtra(DirectPadProbe.EXTRA_WATCH_MS, parsed.watchMs)
            .putExtra(DirectPadProbe.EXTRA_REGION, parsed.region).putExtra(DirectPadProbe.EXTRA_FIRST, parsed.first))
        val started = SystemClock.uptimeMillis()
        val deadline = started + DirectPadProbe.timeoutMs(parsed)
        while (!result.isFile) {
            val now = SystemClock.uptimeMillis()
            if (now - started > 3_000 && !accepted.isFile) {
                throw AgentException("DIRECT_PROBE_SILENT", "The Direct engine process did not take the request: this build's engine activity has no probe, or the game is not in front")
            }
            if (now > deadline) throw AgentException("DIRECT_PROBE_SILENT", "The Direct engine process took the request and did not answer in time")
            Thread.sleep(20)
        }
        Thread.sleep(20)  // the file is written in one go, then renamed into place; this is only for a slow rename
        val answer = try {
            JSONObject(result.readText())
        } catch (e: Exception) {
            throw AgentException("DIRECT_PROBE_FAILED", "The Direct engine process wrote an answer that is not JSON")
        } finally {
            result.delete(); accepted.delete()
        }
        answer
    }

    private fun directRunning(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return true
        val name = context.packageName + ":direct"
        return manager.runningAppProcesses?.any { it.processName == name } ?: true
    }
}
