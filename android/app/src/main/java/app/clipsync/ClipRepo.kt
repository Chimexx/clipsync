package app.clipsync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.IOException
import java.util.UUID

/** Send / receive logic shared by the main process and the :watch process. Blocking: call off the main thread. */
object ClipRepo {
    const val MARKER = "com.clipsync.remote"
    private const val SENSITIVE = "android.content.extra.IS_SENSITIVE"
    private const val MAX_BYTES = 65_536
    private const val ECHO_WINDOW_MS = 5_000L
    private const val DUP_WINDOW_MS = 10_000L

    /** Text of the current clipboard, or null if it is empty, ours (marked), or sensitive. Call only while focused. */
    fun readLocal(ctx: Context): String? {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        val clip = try { cm.primaryClip } catch (_: SecurityException) { null } ?: return null
        if (clip.itemCount == 0) return null
        val extras = clip.description.extras
        if (extras?.getBoolean(MARKER, false) == true) return null
        if (extras?.getBoolean(SENSITIVE, false) == true) return null
        return clip.getItemAt(0).coerceToText(ctx)?.toString()?.takeIf { it.isNotBlank() }
    }

    /**
     * Encrypts [text], queues it and tries to upload straight away. Returns false if skipped.
     * [fromOpen]: the text was merely sitting on the clipboard when the app opened, not freshly copied,
     * so never resend something we already sent or received (it would overwrite the other device's clipboard).
     */
    fun send(ctx: Context, text: String, fromOpen: Boolean = false): Boolean {
        val cfg = Cfg.of(ctx)
        if (!cfg.paired) return false
        if (text.toByteArray().size > MAX_BYTES) return false
        val fp = Crypto.fingerprint(text)
        val now = System.currentTimeMillis()
        if (fromOpen && (fp == cfg.lastSentFp || fp == cfg.lastRecvFp)) return false
        if (fp == cfg.lastRecvFp && now - cfg.lastRecvAt < ECHO_WINDOW_MS) return false // echo of a clip we just wrote
        if (fp == cfg.lastSentFp && now - cfg.lastSentAt < DUP_WINDOW_MS) return false
        val id = UUID.randomUUID().toString()
        val dev = cfg.device!!
        val blob = Crypto.encrypt(text, id, dev, now)
        val db = Db.of(ctx)
        db.addOutbox(Db.Out(id, now, fp, blob))
        db.addHistory(Db.Hist(id, "out", text, now))
        cfg.lastSentFp = fp; cfg.lastSentAt = now
        if (!flush(ctx)) enqueue(ctx)
        return true
    }

    /** Uploads queued clips. True when the outbox is empty afterwards. */
    fun flush(ctx: Context): Boolean {
        val db = Db.of(ctx)
        val relay = Relay.forConfig(Cfg.of(ctx)) ?: return false
        db.pruneOutbox(System.currentTimeMillis() - 3 * 24 * 3600 * 1000L)   // the relay would expire them anyway
        try {
            for (o in db.outbox()) if (relay.postClip(o)) db.dropOutbox(o.id)
        } catch (_: IOException) { return false }
        return db.outbox().isEmpty()
    }

    /** Pulls clips waiting on the relay, puts the newest on the clipboard, acknowledges them. Returns how many. */
    fun collect(ctx: Context): Int {
        val cfg = Cfg.of(ctx)
        if (!cfg.paired) return 0
        val relay = Relay.forConfig(cfg) ?: return 0
        val clips = try { relay.pending() } catch (_: IOException) { return 0 }
        if (clips.isEmpty()) return 0
        val db = Db.of(ctx)
        val done = ArrayList<String>()
        var newest: String? = null
        for (c in clips) {
            try {
                val text = Crypto.decrypt(c.blob, c.id, c.from, c.ts)
                db.addHistory(Db.Hist(c.id, "in", text, c.ts))
                newest = text
            } catch (_: Exception) { /* undecryptable: drop it so it cannot pile up */ }
            done += c.id
        }
        newest?.let { setClipboard(ctx, it) }
        try { relay.ack(done) } catch (_: IOException) { /* will be offered again; same ids just overwrite */ }
        return clips.size
    }

    private fun setClipboard(ctx: Context, text: String) {
        val cfg = Cfg.of(ctx)
        cfg.lastRecvFp = Crypto.fingerprint(text); cfg.lastRecvAt = System.currentTimeMillis()
        val clip = ClipData.newPlainText("ClipSync", text)
        clip.description.extras = PersistableBundle().apply { putBoolean(MARKER, true) }
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    fun enqueue(ctx: Context) {
        val req = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("sync", ExistingWorkPolicy.REPLACE, req)
    }
}

class SyncWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val ok = ClipRepo.flush(applicationContext)
        ClipRepo.collect(applicationContext)
        return if (ok) Result.success() else Result.retry()
    }
}
