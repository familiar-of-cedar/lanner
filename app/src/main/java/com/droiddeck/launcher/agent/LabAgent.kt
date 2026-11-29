package com.droiddeck.launcher.agent

import org.json.JSONObject
import java.security.MessageDigest

/**
 * Lab agent: while the phone is down ([LabDown]) and Setup > Diagnostics > Lab agent is on, take one job at a time from
 * the operator's lab server (LAB-API.md: GET /lab/next, POST /lab/state heartbeats, PUT /lab/artifact, POST /lab/done)
 * and run it in the app. The bearer token is the one "Pair with Claude" made ([RemotePairing]); the server maps it to the
 * device.
 *
 * Any wake, unlock, unplug or motion stops the running job within [CHECK_MS] (the runner checks [Job.stop] that often),
 * the runner restores what it changed, and the job is reported `aborted` with `summary.reason = "user"`, so the server
 * puts it back in the queue. Heat stops it the same way with reason "hot".
 *
 * Job kinds: [RUNNERS] run here. CPU/engine/Direct/A-A bench kinds ([LATER]) are allowed on this phone but have no
 * in-app runner yet, so they fail with a reason instead of running half-built. Anything else (GPU benches: px10 has a
 * PowerVR GPU) fails as not allowed. A job that would start Slay the Spire 2 first has to pass [steamBranchOk].
 */
object LabAgent {
    const val CHECK_MS = 100L
    const val HEARTBEAT_MS = 30_000L
    const val WAIT_S = 50

    /** The lab server, as the loop needs it. Codes are HTTP status codes (-1: no connection). */
    interface Api {
        fun next(waitS: Int): Pair<Int, String?>
        fun state(body: JSONObject): Int
        fun artifact(id: String, relpath: String, bytes: ByteArray): Int
        fun done(id: String, body: JSONObject): Int
    }

    /** What the phone looks like now. */
    interface Probe {
        /** null when down ([LabDown.notDownReason]). */
        fun notDown(): String?
        fun battery(): Int
        fun tempC(): Double
        fun thermalStatus(): Int
        fun nowMs(): Long
        /** Set by the service's receivers the moment the screen turns on, the phone unplugs or moves. */
        fun interrupted(): String? = null
    }

    class Stop(val status: String, val reason: String) : RuntimeException(reason)

    /** Handed to a runner: [stop] throws [Stop] when the job must end; call it at least every [CHECK_MS]. */
    class Job(val json: JSONObject, private val api: Api, private val probe: Probe, private val build: String,
              private val background: (() -> Unit) -> Unit = { it() }) {
        val id: String = json.optString("id")
        val params: JSONObject = json.optJSONObject("params") ?: JSONObject()
        private var lastBeat = Long.MIN_VALUE

        fun stop() {
            (probe.interrupted() ?: probe.notDown())?.let { throw Stop("aborted", "user") }
            LabGuard.stopReason(probe.tempC(), probe.thermalStatus())?.let { throw Stop("aborted", "hot: $it") }
            val now = probe.nowMs()
            if (lastBeat == Long.MIN_VALUE || now - lastBeat >= HEARTBEAT_MS) {
                lastBeat = now
                val body = stateBody("running", probe, build).put("job", id)
                background { api.state(body) } // off the runner's thread, so a slow request never delays an abort
            }
        }

        fun upload(relpath: String, bytes: ByteArray): Boolean = api.artifact(id, relpath, bytes) == 204

        /** Sleeps [ms] in [CHECK_MS] steps, checking [stop] between them. */
        fun sleep(ms: Long, sleeper: (Long) -> Unit) {
            var left = ms
            while (left > 0) { stop(); val step = minOf(CHECK_MS, left); sleeper(step); left -= step }
            stop()
        }
    }

    /** Runs a job and returns its summary; throws [Stop] to end it early. Must undo what it changed in a finally. */
    fun interface Runner { fun run(job: Job, sleeper: (Long) -> Unit): JSONObject }

    val RUNNERS: Map<String, Runner> = mapOf(
        // Test job: optional params.seconds of waiting (abortable), then ok.
        "noop" to Runner { job, sleeper ->
            job.sleep(job.params.optLong("seconds", 0L).coerceIn(0L, 3600L) * 1000L, sleeper)
            JSONObject().put("ran", "noop")
        },
        // In-app CPU loop: sha256 over 64 KB blocks for params.seconds (default 30), times each block.
        "cpu" to Runner { job, _ -> cpuBench(job, job.params.optLong("seconds", 30L).coerceIn(1L, 1800L) * 1000L) },
    )

    /** Allowed on px10 (CPU/engine/Direct/A-A screen/confirm benches), no in-app runner yet. */
    val LATER = setOf("screen", "confirm", "engine", "engine-cpu", "direct", "aa", "a-a")

    /** Kinds whose arms start Slay the Spire 2 (app 2868840). */
    private val GAME_KINDS = setOf("screen", "confirm", "engine", "engine-cpu", "direct", "aa", "a-a")

    /**
     * Slay the Spire 2 runs only on the branch Cedar's desktop is on: the job must say `params.steam_branch` =
     * "public-beta" and `params.desktop_branch` the same (the queuing side reads the desktop's branch).
     */
    fun steamBranchOk(params: JSONObject): Boolean {
        val branch = params.optString("steam_branch")
        return branch == "public-beta" && params.optString("desktop_branch") == branch
    }

    /** Why the job can't run here, or null. */
    fun refuse(job: JSONObject, appVersion: Int): String? {
        val kind = job.optString("kind")
        val min = job.optInt("apk_min_version", 0)
        return when {
            kind !in RUNNERS && kind !in LATER -> "kind '$kind' not allowed on this phone (CPU/engine/Direct/A-A benches only)"
            min > appVersion -> "apk too old"
            kind in GAME_KINDS && !steamBranchOk(job.optJSONObject("params") ?: JSONObject()) ->
                "Steam branch check failed (needs params.steam_branch = desktop_branch = public-beta)"
            kind !in RUNNERS -> "kind '$kind' has no in-app runner yet"
            else -> null
        }
    }

    fun stateBody(state: String, probe: Probe, build: String): JSONObject = JSONObject()
        .put("state", state).put("battery", probe.battery()).put("temp", probe.tempC())
        .put("thermal", probe.thermalStatus()).put("build", build)

    /**
     * One turn of the loop. Returns a one-line status for Diagnostics, and whether a job was handled.
     * The caller sleeps between turns when nothing ran.
     */
    fun turn(api: Api, probe: Probe, appVersion: Int, build: String, sleeper: (Long) -> Unit,
             runners: Map<String, Runner> = RUNNERS, background: (() -> Unit) -> Unit = { it() }): Pair<String, Boolean> {
        probe.notDown()?.let { return "waiting: $it" to false }
        LabGuard.skipReason(probe.battery(), probe.tempC(), probe.thermalStatus())?.let { return "skipping: $it" to false }
        api.state(stateBody("down", probe, build))
        val (code, text) = api.next(WAIT_S)
        if (code == 204) return "down, no job" to false
        if (code != 200 || text == null) return "server: HTTP $code" to false
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return "server: bad job" to false
        val id = json.optString("id")
        val kind = json.optString("kind")
        refuse(json, appVersion)?.let { reason ->
            api.done(id, JSONObject().put("status", "failed").put("summary", JSONObject().put("reason", reason)))
            return "job $id ($kind) failed: $reason" to true
        }
        val job = Job(json, api, probe, build, background)
        val (status, summary) = try {
            job.stop() // the long poll took up to 50 s: still down?
            "ok" to runners.getValue(kind).run(job, sleeper)
        } catch (s: Stop) {
            s.status to JSONObject().put("reason", s.reason)
        } catch (e: Exception) {
            "failed" to JSONObject().put("reason", "${e.javaClass.simpleName}: ${e.message}")
        }
        api.done(id, JSONObject().put("status", status).put("summary", summary))
        if (status == "aborted") api.state(stateBody("aborted", probe, build).put("job", id))
        val why = summary.optString("reason").takeIf { status != "ok" && it.isNotEmpty() }?.let { ": $it" } ?: ""
        return "job $id ($kind) $status$why" to true
    }

    internal fun cpuBench(job: Job, durationMs: Long): JSONObject {
        val block = ByteArray(64 * 1024) { it.toByte() }
        val md = MessageDigest.getInstance("SHA-256")
        val times = ArrayList<Long>()
        val start = System.nanoTime()
        var lastCheck = start
        while (System.nanoTime() - start < durationMs * 1_000_000L) {
            val t0 = System.nanoTime()
            md.update(block); md.digest()
            val t1 = System.nanoTime()
            times += t1 - t0
            if (t1 - lastCheck >= CHECK_MS * 1_000_000L) { job.stop(); lastCheck = t1 }
        }
        job.stop()
        times.sort()
        fun pct(p: Double) = if (times.isEmpty()) 0L else times[((times.size - 1) * p).toInt()]
        val summary = JSONObject().put("blocks", times.size)
            .put("mb_per_s", if (times.isEmpty()) 0.0 else times.size * 64.0 / 1024.0 / ((System.nanoTime() - start) / 1e9))
            .put("p50_us", pct(0.5) / 1000.0).put("p99_us", pct(0.99) / 1000.0)
        job.upload("cpu.json", summary.toString().toByteArray(Charsets.UTF_8))
        return summary
    }

    /** The real server: [RemotePairing.BASE] with the pairing token. */
    class Http(private val token: String) : Api {
        private fun send(method: String, path: String, body: ByteArray?, type: String?): Pair<Int, String?> =
            runCatching { RemotePairing.call(method, path, token, body, type) }.getOrDefault(-1 to null)
        private fun json(o: JSONObject) = o.toString().toByteArray(Charsets.UTF_8)
        override fun next(waitS: Int) = send("GET", "/lab/next?wait=$waitS", null, null)
        override fun state(body: JSONObject) = send("POST", "/lab/state", json(body), "application/json").first
        override fun artifact(id: String, relpath: String, bytes: ByteArray) =
            send("PUT", "/lab/artifact/$id/$relpath", bytes, "application/octet-stream").first
        override fun done(id: String, body: JSONObject) = send("POST", "/lab/done/$id", json(body), "application/json").first
    }
}
