package com.droiddeck.launcher.agent

import android.content.Context
import android.util.Base64
import android.util.Log
import com.droiddeck.launcher.core.CredentialCipher
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * "Pair with Claude" and the server transport for [AgentRemote].
 *
 * Pairing: the app makes its own bearer token, keeps it sealed with the app's keystore key ([CredentialCipher]) and
 * sends only its SHA-256 to `POST /pair/start`, which answers a 6-digit code and a pairing id. The person reads the
 * code to Claude, the operator approves it on the server (`lanner-lab pair <code> <device>`), and the next
 * `GET /pair/poll` names the device: from then on the token works. Codes last 10 minutes and work once. The token
 * itself never leaves the phone except in the Authorization header to [BASE].
 *
 * Transport: while Remote control is on and the phone is paired, long-polls `GET /remote/inbox?wait=50`; each command
 * is the same signed file as the repository transport and goes through [AgentRemote.handle]; answers are posted to
 * `/remote/outbox/<id>` and pictures put to `/remote/outbox/<id>.jpg`.
 */
object RemotePairing {
    private const val TAG = "RemotePairing"
    const val BASE = "https://apps.comb.chat/lab-api"
    private const val PREFS = "agent_remote_pair"
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun paired(context: Context): Boolean = prefs(context).getString("device", null) != null && token(context) != null

    fun device(context: Context): String? = prefs(context).getString("device", null)

    /** The bearer token, for the lab agent's job loop (the server takes the same token on the /lab calls). */
    internal fun bearer(context: Context): String? = token(context)

    private fun token(context: Context): String? = prefs(context).getString("token", null)?.let { sealed ->
        runCatching { CredentialCipher.open(JSONObject(sealed), CredentialCipher.Keystore) }.getOrNull()
    }

    /** The code on screen while a pairing waits for approval, with its expiry (epoch ms). */
    fun pendingCode(context: Context): Pair<String, Long>? {
        val p = prefs(context)
        val code = p.getString("code", null)?.takeIf { it.isNotEmpty() } ?: return null
        val until = p.getLong("code_until", 0L)
        return if (until > System.currentTimeMillis()) code to until else null
    }

    fun lastError(context: Context): String? = prefs(context).getString("error", null)

    fun forget(context: Context) {
        prefs(context).edit().clear().apply()
    }

    internal fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    internal fun newToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }
        .let { Base64.encodeToString(it, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) }

    @Volatile private var polling: Thread? = null

    /** Starts a pairing on a background thread; [changed] runs (off the main thread) whenever the state moves. */
    fun begin(context: Context, changed: () -> Unit) {
        val app = context.applicationContext
        Thread({
            try {
                val token = newToken()
                val body = JSONObject().put("token_sha256", sha256Hex(token)).put("label", android.os.Build.MODEL ?: "")
                    .put("model", android.os.Build.MODEL ?: "").put("android", android.os.Build.VERSION.RELEASE ?: "")
                    .put("app_version", "${com.droiddeck.launcher.BuildConfig.VERSION_NAME} (${com.droiddeck.launcher.BuildConfig.VERSION_CODE})")
                DeviceFingerprint.of(app)?.let { body.put("fp", it) }
                val (code, reply) = call("POST", "/pair/start", null, body.toString().toByteArray(Charsets.UTF_8), "application/json")
                if (code != 200 || reply == null) {
                    prefs(app).edit().putString("error", if (code == 429) "too many codes, wait 10 minutes" else "server said $code").apply()
                    return@Thread
                }
                val answer = JSONObject(reply)
                prefs(app).edit()
                    .putString("pending_token", CredentialCipher.seal(token, CredentialCipher.Keystore).toString())
                    .putString("pair", answer.getString("pair"))
                    .putString("code", answer.optString("code"))   // "" when the server approved this fingerprint at once
                    .putLong("code_until", System.currentTimeMillis() + answer.optLong("expires_in", 600) * 1000)
                    .remove("error").commit()
                changed()
                waitForApproval(app, changed)
            } catch (e: Exception) {
                prefs(app).edit().putString("error", "could not reach the server (${e.javaClass.simpleName})").apply()
            } finally {
                changed()
            }
        }, "remote-pairing").apply { polling = this; start() }
    }

    private fun waitForApproval(app: Context, changed: () -> Unit) {
        val pair = prefs(app).getString("pair", null) ?: return
        // Waits on the pairing itself, not on a code: a fingerprint the server pre-approved has no code to show.
        while (prefs(app).getString("pair", null) != null && System.currentTimeMillis() < prefs(app).getLong("code_until", 0L)) {
            Thread.sleep(3_000)
            val (code, reply) = runCatching { call("GET", "/pair/poll?pair=$pair", null, null, null) }.getOrDefault(-1 to null)
            when (code) {
                200 -> {
                    val device = runCatching { JSONObject(reply!!).getString("device") }.getOrNull() ?: return
                    val p = prefs(app)
                    p.edit().putString("token", p.getString("pending_token", null)).putString("device", device)
                        .remove("pending_token").remove("pair").remove("code").remove("code_until").remove("error").commit()
                    changed()
                    AgentRemote.start(app)
                    return
                }
                404, 410 -> {
                    prefs(app).edit().remove("code").remove("pair").remove("pending_token")
                        .putString("error", "the code expired; try again").apply()
                    return
                }
            }
        }
        prefs(app).edit().remove("code").remove("pair").remove("pending_token").putString("error", "the code expired; try again").apply()
    }

    // ---- transport ----

    internal fun loop(context: Context, running: () -> Boolean) {
        var backoff = 5_000L
        while (running()) {
            val token = token(context)
            if (token == null || device(context) == null) {
                try { Thread.sleep(30_000) } catch (_: InterruptedException) { return }
                continue
            }
            try {
                val (code, reply) = call("GET", "/remote/inbox?wait=50", token, null, null)
                when (code) {
                    200 -> {
                        val commands = JSONObject(reply ?: "{}").optJSONArray("commands")
                        for (i in 0 until (commands?.length() ?: 0)) {
                            val file = commands!!.optJSONObject(i) ?: continue
                            val id = file.optString("id").takeIf { ID.matches(it) } ?: continue
                            val out = AgentRemote.handle(context, id, file) { name, bytes ->
                                call("PUT", "/remote/outbox/$name", token, bytes, "image/jpeg").first == 204
                            }
                            call("POST", "/remote/outbox/$id", token, out.toString().toByteArray(Charsets.UTF_8), "application/json")
                        }
                        backoff = 5_000L
                    }
                    204 -> backoff = 5_000L
                    401 -> {
                        prefs(context).edit().putString("error", "the server no longer accepts this pairing; pair again").apply()
                        Thread.sleep(5 * 60_000L)
                    }
                    else -> { Thread.sleep(backoff); backoff = (backoff * 2).coerceAtMost(5 * 60_000L) }
                }
            } catch (_: InterruptedException) {
                return
            } catch (e: Exception) {
                Log.i(TAG, "inbox poll failed: ${e.javaClass.simpleName}")
                try { Thread.sleep(backoff) } catch (_: InterruptedException) { return }
                backoff = (backoff * 2).coerceAtMost(5 * 60_000L)
            }
        }
    }

    internal fun call(method: String, path: String, token: String?, body: ByteArray?, type: String?): Pair<Int, String?> {
        val conn = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 75_000
            setRequestProperty("User-Agent", "lanner-remote")
            token?.let { setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                doOutput = true
                setFixedLengthStreamingMode(body.size)
                setRequestProperty("Content-Type", type ?: "application/octet-stream")
            }
        }
        return try {
            body?.let { b -> conn.outputStream.use { it.write(b) } }
            val code = conn.responseCode
            val text = if (code in 200..299 && code != 204) conn.inputStream.use { String(it.readBytes(), Charsets.UTF_8) } else null
            code to text
        } finally { conn.disconnect() }
    }
}
