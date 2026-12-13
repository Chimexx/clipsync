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

    /** True when the relay accepted (or recognised) the clip. Throws IOException when offline. */
    fun postClip(o: Db.Out): Boolean {
        val r = call("POST", "/v1/clips", JSONObject().put("id", o.id).put("ts", o.ts).put("fp", o.fp).put("blob", o.blob))
        if (r.code == 401 || r.code == 409) throw IOException("not paired (${r.code})")
        return r.code in 200..299 || r.code == 400 // 400 = malformed; retrying would never help
    }

    fun pending(): List<Clip> {
        val r = call("GET", "/v1/pending")
        if (r.code != 200) throw IOException("pending ${r.code}")
        val a: JSONArray = r.body?.optJSONArray("clips") ?: return emptyList()
        return List(a.length()) {
            val o = a.getJSONObject(it)
            Clip(o.getString("id"), o.getString("from"), o.getLong("ts"), o.getString("fp"), o.getString("blob"))
        }
    }

    fun ack(ids: List<String>) {
        if (ids.isEmpty()) return
        call("POST", "/v1/ack", JSONObject().put("ids", JSONArray(ids)))
    }

    companion object {
        fun sha256Hex(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        fun forConfig(cfg: Cfg): Relay? {
            val r = cfg.relay; val u = cfg.user; val t = cfg.token
            return if (r != null && u != null && t != null) Relay(r, u, t) else null
        }
    }
}
