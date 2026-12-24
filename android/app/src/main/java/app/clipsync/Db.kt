package app.clipsync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * One small SQLite file shared by the main process and the :watch process
 * (SQLite is safe across processes; SharedPreferences is not).
 */
class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "clipsync.db", null, 1) {

    override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)")
        db.execSQL("CREATE TABLE outbox (id TEXT PRIMARY KEY, ts INTEGER NOT NULL, fp TEXT NOT NULL, blob TEXT NOT NULL, created INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE history (id TEXT PRIMARY KEY, dir TEXT NOT NULL, text TEXT NOT NULL, ts INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}

    // ---- key/value -------------------------------------------------------
    fun get(k: String): String? = readableDatabase.rawQuery("SELECT v FROM kv WHERE k=?", arrayOf(k)).use {
        if (it.moveToFirst()) it.getString(0) else null
    }

    fun put(k: String, v: String) {
        writableDatabase.insertWithOnConflict("kv", null, ContentValues().apply { put("k", k); put("v", v) }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun remove(k: String) { writableDatabase.delete("kv", "k=?", arrayOf(k)) }

    // ---- outbox ----------------------------------------------------------
    data class Out(val id: String, val ts: Long, val fp: String, val blob: String)

    fun addOutbox(o: Out) {
        writableDatabase.insertWithOnConflict("outbox", null, ContentValues().apply {
            put("id", o.id); put("ts", o.ts); put("fp", o.fp); put("blob", o.blob); put("created", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun outbox(): List<Out> = readableDatabase.rawQuery("SELECT id, ts, fp, blob FROM outbox ORDER BY created", null).use {
        buildList { while (it.moveToNext()) add(Out(it.getString(0), it.getLong(1), it.getString(2), it.getString(3))) }
    }

    fun dropOutbox(id: String) { writableDatabase.delete("outbox", "id=?", arrayOf(id)) }

    /** Clips the relay would have expired anyway. */
    fun pruneOutbox(olderThanMs: Long) { writableDatabase.delete("outbox", "created < ?", arrayOf(olderThanMs.toString())) }

    // ---- history (local only, newest 50) ----------------------------------
    data class Hist(val id: String, val dir: String, val text: String, val ts: Long)

    fun addHistory(h: Hist) {
        val db = writableDatabase
        db.insertWithOnConflict("history", null, ContentValues().apply {
            put("id", h.id); put("dir", h.dir); put("text", h.text); put("ts", h.ts)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        db.execSQL("DELETE FROM history WHERE id NOT IN (SELECT id FROM history ORDER BY ts DESC LIMIT 50)")
    }

    fun history(): List<Hist> = readableDatabase.rawQuery("SELECT id, dir, text, ts FROM history ORDER BY ts DESC", null).use {
        buildList { while (it.moveToNext()) add(Hist(it.getString(0), it.getString(1), it.getString(2), it.getLong(3))) }
    }

    fun hasReceived(id: String): Boolean =
        readableDatabase.rawQuery("SELECT 1 FROM history WHERE id=? AND dir='in'", arrayOf(id)).use { it.moveToFirst() }

    fun wipe() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (t in listOf("kv", "outbox", "history")) db.execSQL("DELETE FROM $t")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    companion object {
        @Volatile private var inst: Db? = null
        fun of(ctx: Context): Db = inst ?: synchronized(this) { inst ?: Db(ctx).also { inst = it } }
    }
}

/** Typed view of the key/value table. */
class Cfg(private val db: Db) {
    var relay: String?; get() = db.get("relay"); set(v) = set("relay", v)
    var user: String?; get() = db.get("user"); set(v) = set("user", v)
    var device: String?; get() = db.get("device"); set(v) = set("device", v)
    var token: String?; get() = db.get("token"); set(v) = set("token", v)
    var auto: Boolean; get() = db.get("auto") == "1"; set(v) = db.put("auto", if (v) "1" else "0")
    var lastRecvFp: String?; get() = db.get("recv_fp"); set(v) = set("recv_fp", v)
    var lastRecvAt: Long; get() = db.get("recv_at")?.toLongOrNull() ?: 0; set(v) = db.put("recv_at", v.toString())
    var lastSentFp: String?; get() = db.get("sent_fp"); set(v) = set("sent_fp", v)
    var lastSentAt: Long; get() = db.get("sent_at")?.toLongOrNull() ?: 0; set(v) = db.put("sent_at", v.toString())
    var logOk: Boolean; get() = db.get("log_ok") == "1"; set(v) = db.put("log_ok", if (v) "1" else "0")
    /** The relay no longer knows this phone (another phone was paired). Cleared by pairing again. */
    var revoked: Boolean; get() = db.get("revoked") == "1"; set(v) = db.put("revoked", if (v) "1" else "0")
    /** The last clip from the Mac could not be decrypted. Cleared by the next good one and by pairing. */
    var keyMismatch: Boolean; get() = db.get("key_mismatch") == "1"; set(v) = db.put("key_mismatch", if (v) "1" else "0")
    /** When the clipboard we last looked at was set; tells a new copy from an old one. */
    var clipStamp: Long; get() = db.get("clip_stamp")?.toLongOrNull() ?: 0; set(v) = db.put("clip_stamp", v.toString())
    /** What auto mode did last, newest first, for the Setup screen. Never contains clip text. */
    val activity: String get() = db.get("activity").orEmpty()
    fun note(line: String) {
        val at = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        db.put("activity", (listOf("$at  $line") + activity.lines().filter { it.isNotBlank() }).take(6).joinToString("\n"))
    }
    /** Do not interrupt the user with the log-access prompt before this time. */
    var nextPromptAt: Long; get() = db.get("next_prompt")?.toLongOrNull() ?: 0; set(v) = db.put("next_prompt", v.toString())
    var beat: Long; get() = db.get("beat")?.toLongOrNull() ?: 0; set(v) = db.put("beat", v.toString())

    val paired: Boolean get() = relay != null && user != null && device != null && token != null && Crypto.hasKeys()

    private fun set(k: String, v: String?) { if (v == null) db.remove(k) else db.put(k, v) }

    companion object { fun of(ctx: Context) = Cfg(Db.of(ctx)) }
}
