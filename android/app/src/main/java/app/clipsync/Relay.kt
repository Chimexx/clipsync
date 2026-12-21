package app.clipsync

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Tiny blocking HTTP client for the relay. Plain java.net so the :watch process stays small. */
class Relay(private val base: String, private val user: String, private val token: String? = null) {

    class Result(val code: Int, val body: JSONObject?)
    class Clip(val id: String, val from: String, val ts: Long, val fp: String, val blob: String)

    private fun call(method: String, path: String, body: JSONObject? = null): Result {
        val c = URL(base.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.setRequestProperty("x-user", user)
            c.setRequestProperty("content-type", "application/json")
            token?.let { c.setRequestProperty("authorization", "Bearer $it") }
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            return Result(code, runCatching { JSONObject(text) }.getOrNull())
        } finally {
            c.disconnect()
        }
    }

    /** Returns the Mac's device id, or null if the relay refused. Throws IOException when offline. */
    fun pairComplete(pairToken: String, device: String, tokenHash: String): String? {
        val r = call("POST", "/v1/pair/complete", JSONObject().put("pairToken", pairToken).put("device", device).put("tokenHash", tokenHash))
        return if (r.code == 200) r.body?.optString("mac") else null
    }

    /** REJECTED: malformed or too big, so retrying would never help. */
    enum class Post { OK, REJECTED, RETRY, REVOKED }

    /** Throws IOException when offline. */
    fun postClip(o: Db.Out): Post {
        val r = call("POST", "/v1/clips", JSONObject().put("id", o.id).put("ts", o.ts).put("fp", o.fp).put("blob", o.blob))
        return when (r.code) {
            // The relay always answers with {"dup":…}. Without it this is some Wi-Fi login page, not the relay.
            in 200..299 -> if (r.body?.has("dup") == true) Post.OK else Post.RETRY
            400, 413 -> if (r.body?.has("error") == true) Post.REJECTED else Post.RETRY
            401 -> if (r.body?.has("error") == true) Post.REVOKED else Post.RETRY
            else -> Post.RETRY
        }
    }

    fun pending(): List<Clip> {
        val r = call("GET", "/v1/pending")
        if (r.code != 200) throw IOException("pending ${r.code}")
        val a: JSONArray = r.body?.optJSONArray("clips") ?: throw IOException("not the relay's answer")
        return List(a.length()) {
            val o = a.getJSONObject(it)
            Clip(o.getString("id"), o.getString("from"), o.getLong("ts"), o.getString("fp"), o.getString("blob"))
        }
    }

    fun ack(ids: List<String>) {
        if (ids.isEmpty()) return
        // The relay takes 500 ids per call.
        for (part in ids.chunked(500)) call("POST", "/v1/ack", JSONObject().put("ids", JSONArray(part)))
    }

    companion object {
        fun sha256Hex(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        fun forConfig(cfg: Cfg): Relay? {
            val r = cfg.relay; val u = cfg.user; val t = cfg.token
            return if (r != null && u != null && t != null) Relay(r, u, t) else null
        }
    }
}
