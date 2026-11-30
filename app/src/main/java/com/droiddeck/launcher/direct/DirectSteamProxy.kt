package com.droiddeck.launcher.direct

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.session.SessionState
import org.json.JSONArray
import org.json.JSONObject

/**
 * Starts and stops the Steam proxy (docs/steam-3.md, docs/direct/lab7-build.md) in the container for a Direct launch, through the same
 * guest agent `droiddeckctl guest` uses. Off unless `DROIDDECK_DIRECT_STEAM_PROXY=auto` is in the launch environment: the lab
 * still starts it by hand by default. It needs a running container session (the agent lives in it) and Setup > Diagnostics >
 * Debugging tools on, like `droiddeckctl guest`; without them the launch is refused with that reason rather than started without Steam.
 *
 * The proxy runs in the container; the engine runs in the app's `:direct` process, so this must run in the app's main process, where the
 * session is (DirectLaunchActivity does). Stopping is by `lanner-steam-run --stop`: the proxy also stops by itself when the game quits.
 *
 * Not proven on the phone (no phone in the build squad); the argument list and the answer parsing are unit-tested.
 */
object DirectSteamProxy {
    const val ENV_MODE = "DROIDDECK_DIRECT_STEAM_PROXY"
    /** Where the container has the proxy, the launcher and Valve's library (the lab's layout). */
    const val ENV_DIR = "DROIDDECK_DIRECT_STEAM_PROXY_DIR"
    const val DEFAULT_DIR = "/opt/lanner-steam"
    const val ENV_WAIT_MS = "DROIDDECK_DIRECT_STEAM_PROXY_WAIT_MS"
    const val DEFAULT_WAIT_MS = 90_000L
    private const val TAG = "DirectSteamProxy"

    /** Unset, empty, `off`, `0` = the lab starts it by hand; `auto` = the host does. Anything else is refused. */
    fun enabled(raw: String?): Boolean = when (raw?.trim()?.lowercase().orEmpty()) {
        "", "off", "0", "false" -> false
        "auto", "on", "1", "true" -> true
        else -> throw IllegalArgumentException("$ENV_MODE=$raw is not supported: use auto, or leave it unset to start the proxy by hand")
    }

    fun waitMs(raw: String?): Long {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return DEFAULT_WAIT_MS
        return s.toLongOrNull()?.takeIf { it in 1_000..600_000 } ?: throw IllegalArgumentException("$ENV_WAIT_MS=$raw is not a time in ms (1000 to 600000)")
    }

    private fun dir(env: Map<String, String>) = env[ENV_DIR]?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: DEFAULT_DIR

    /** The container's command line for the detached start (the same one steam-3.md section 3 gives for `droiddeckctl guest`). */
    fun startArgv(appId: String, env: Map<String, String>): List<String> {
        val d = dir(env)
        return listOf("$d/lanner-steam-run", "--detach", "--app", appId, "--socket", DirectEngine.GUEST_STEAM_SOCKET,
            "--lib", "$d/valve/libsteam_api64.so", "--proxy", "$d/lanner-steam-proxy",
            "--wait-ms", waitMs(env[ENV_WAIT_MS]).toString(), "--log", "/tmp/lanner-steam-$appId.log")
    }

    fun stopArgv(env: Map<String, String>): List<String> = listOf("${dir(env)}/lanner-steam-run", "--stop", "--socket", DirectEngine.GUEST_STEAM_SOCKET)

    sealed class Outcome {
        class Started(val line: String) : Outcome()
        class Failed(val reason: String) : Outcome()
    }

    /** The guest's answer to the start: exit 0 is "accepting connections" (one line, the proxy pid); anything else is a refusal with what the launcher said. */
    fun outcome(exitCode: Int?, stdout: String, stderr: String): Outcome =
        if (exitCode == 0) Outcome.Started(stdout.trim().lineSequence().lastOrNull().orEmpty())
        else Outcome.Failed("lanner-steam-run exited with ${exitCode ?: "no status"}: ${(stderr.ifBlank { stdout }).trim().takeLast(400)}")

    private fun exec(context: Context, argv: List<String>, seconds: Double): Outcome {
        if (!SessionState.running) return Outcome.Failed("there is no running container session, so there is nowhere to start the Steam proxy (start a session first, or leave $ENV_MODE unset and start it by hand)")
        val request = JSONObject().put("kind", "exec").put("argv", JSONArray(argv)).put("timeout", seconds).put("env", JSONObject())
        return try {
            val r = AgentGuest.call(context, request, (seconds * 1000).toLong() + 10_000)
            outcome(if (r.has("exitCode")) r.optInt("exitCode") else null,
                r.optJSONObject("stdout")?.optString("text").orEmpty(), r.optJSONObject("stderr")?.optString("text").orEmpty())
        } catch (e: Exception) {
            Outcome.Failed("${e.message ?: e.toString()}")
        }
    }

    /** Blocks until the proxy accepts connections (or fails). Call off the main thread. */
    fun start(context: Context, appId: String, env: Map<String, String>): Outcome =
        exec(context, startArgv(appId, env), 60.0).also { Log.i(TAG, "start: " + when (it) { is Outcome.Started -> "ok ${it.line}"; is Outcome.Failed -> "failed ${it.reason}" }) }

    fun stop(context: Context, env: Map<String, String>) {
        val o = exec(context, stopArgv(env), 30.0)
        Log.i(TAG, "stop: " + when (o) { is Outcome.Started -> "ok ${o.line}"; is Outcome.Failed -> "not stopped: ${o.reason}" })
    }
}
