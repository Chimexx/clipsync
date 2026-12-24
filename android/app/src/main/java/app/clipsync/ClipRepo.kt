package app.clipsync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.text.Html
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException

/**
 * Send / receive logic shared by the main process and the :watch process. Blocking: call off the main thread.
 * Nothing here throws: it runs on bare threads, where an exception would take the whole process down.
 */
object ClipRepo {
    const val MARKER = "com.clipsync.remote"
    private const val TAG = "ClipSync"
    private const val SENSITIVE = "android.content.extra.IS_SENSITIVE"
    private const val MAX_BYTES = 65_536
    private const val ECHO_WINDOW_MS = 5_000L
    private const val DUP_WINDOW_MS = 10_000L

    /** [visible] is false when Android gave us nothing at all: not focused yet, or the clipboard is empty. */
    class Local(val visible: Boolean, val text: String?, val stamp: Long = 0, val unchanged: Boolean = false)

    /** DONE: nothing left to send. RETRY: offline or relay trouble. REVOKED: this phone is no longer paired. */
    enum class Flush { DONE, RETRY, REVOKED }

    /**
     * Reads the current clipboard. Text is null if it is ours (marked), sensitive or not text. Call only while focused.
     * If it was set at [lastStamp] it is not read at all, which also avoids Android's "pasted from your clipboard" message.
     */
    fun readLocal(ctx: Context, lastStamp: Long = 0): Local = try {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        val stamp = cm.primaryClipDescription?.timestamp ?: 0
        if (stamp != 0L && stamp == lastStamp) Local(true, null, stamp, unchanged = true)
        else {
            val clip = cm.primaryClip
            if (clip == null) Local(false, null) else Local(true, textOf(clip), stamp)
        }
    } catch (e: Exception) {
        Log.w(TAG, "clipboard read failed: $e"); Local(false, null)
    }

    private fun textOf(clip: ClipData): String? {
        val extras = clip.description.extras
        if (extras?.getBoolean(MARKER, false) == true || extras?.getBoolean(SENSITIVE, false) == true) return null
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i)
            // Not coerceToText(): that opens content:// files on the calling thread, and for an image it
            // returns the "content://…" address, which would then be sent as if it were text.
            val t = item.text?.toString()
                ?: item.htmlText?.let { Html.fromHtml(it, Html.FROM_HTML_MODE_COMPACT).toString().trim() }
                ?: item.uri?.takeIf { it.scheme == "http" || it.scheme == "https" }?.toString()
            if (!t.isNullOrBlank()) return t
        }
        return null
    }

    /**
     * Encrypts [text] and stores it in the outbox; no network. Returns false if skipped. Call [flush] afterwards.
     * [catchUp]: the text was merely sitting on the clipboard (app opened, watcher restarted), not freshly copied,
     * so never resend something we already sent or received (it would overwrite the other device's clipboard).
     * [force]: the user asked for exactly this text, so send it whatever happened before.
     */
    @Synchronized fun queue(ctx: Context, text: String, catchUp: Boolean = false, force: Boolean = false): Boolean = try {
        val cfg = Cfg.of(ctx)
        val dev = cfg.device
        val now = System.currentTimeMillis()
        if (!cfg.paired || dev == null || text.toByteArray().size > MAX_BYTES) false
        else {
            val fp = Crypto.fingerprint(text)
            val skip = !force && ((catchUp && (fp == cfg.lastSentFp || fp == cfg.lastRecvFp)) ||
                (fp == cfg.lastRecvFp && now - cfg.lastRecvAt in 0 until ECHO_WINDOW_MS) || // echo of a clip we just wrote
                (fp == cfg.lastSentFp && now - cfg.lastSentAt in 0 until DUP_WINDOW_MS))
            if (skip) false
            else {
                val id = UUID.randomUUID().toString()
                val db = Db.of(ctx)
                db.addOutbox(Db.Out(id, now, fp, Crypto.encrypt(text, id, dev, now)))
                db.addHistory(Db.Hist(id, "out", text, now))
                cfg.lastSentFp = fp; cfg.lastSentAt = now
                cfg.lastRecvAt = 0   // the Mac will hold this text now, so re-copying the received one is not an echo
                true
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "could not queue clip: $e"); false
    }

    private val flushLock = Any()

    /** Uploads queued clips in order, stopping at the first failure so that an older clip never lands after a newer one. */
    fun flush(ctx: Context): Flush = synchronized(flushLock) {
        try {
            val cfg = Cfg.of(ctx)
            val relay = Relay.forConfig(cfg) ?: return Flush.REVOKED
            val db = Db.of(ctx)
            db.pruneOutbox(System.currentTimeMillis() - 3 * 24 * 3600 * 1000L)   // the relay would expire them anyway
            for (o in db.outbox()) when (relay.postClip(o)) {
                Relay.Post.OK, Relay.Post.REJECTED -> db.dropOutbox(o.id)
                Relay.Post.RETRY -> return Flush.RETRY
                Relay.Post.REVOKED -> { cfg.revoked = true; return Flush.REVOKED }
            }
            Flush.DONE
        } catch (e: Exception) {
            Log.w(TAG, "upload failed, will retry: $e"); Flush.RETRY
        }
    }

    private val collectLock = Any()

    /** Pulls clips waiting on the relay, puts the newest on the clipboard, acknowledges them. Returns how many were new, or -1 on failure. */
    fun collect(ctx: Context): Int = synchronized(collectLock) {
        try {
            val cfg = Cfg.of(ctx)
            if (!cfg.paired) return 0
            val relay = Relay.forConfig(cfg) ?: return 0
            val db = Db.of(ctx)
            val done = ArrayList<String>()
            val fresh = ArrayList<Pair<Relay.Clip, String>>()
            for (c in relay.pending()) {
                // Already handled, but the acknowledgement got lost: do not put old text back on the clipboard.
                if (db.hasReceived(c.id)) { done += c.id; continue }
                try {
                    fresh += c to Crypto.decrypt(c.blob, c.id, c.from, c.ts)
                    if (cfg.keyMismatch) cfg.keyMismatch = false
                } catch (e: Exception) {
                    // A bad clip can never be read, so drop it. Anything else (Keystore busy) may work next time.
                    if (e !is AEADBadTagException && e !is IllegalArgumentException) { Log.w(TAG, "decrypt postponed: $e"); continue }
                    cfg.keyMismatch = true
                    cfg.note("A clip from the Mac could not be read: the keys do not match")
                }
                done += c.id
            }
            fresh.lastOrNull()?.let { setClipboard(ctx, it.second) }
            val now = System.currentTimeMillis()
            // Own clock, not the Mac's: if they differ, sorting by the sender's time could prune a new clip at once.
            fresh.forEachIndexed { i, (c, text) -> db.addHistory(Db.Hist(c.id, "in", text, now + i)) }
            relay.ack(done)
            fresh.size
        } catch (e: Exception) {
            Log.w(TAG, "fetch failed: $e"); -1
        }
    }

    private fun setClipboard(ctx: Context, text: String) {
        val cfg = Cfg.of(ctx)
        cfg.lastRecvFp = Crypto.fingerprint(text); cfg.lastRecvAt = System.currentTimeMillis()
        cfg.lastSentAt = 0   // both clipboards changed, so copying our last clip again is not a duplicate
        val clip = ClipData.newPlainText("ClipSync", text)
        clip.description.extras = PersistableBundle().apply { putBoolean(MARKER, true) }
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    /**
     * Main process only: uploads later, when there is a network. WorkManager is not set up in the :watch process,
     * and getInstance() throws there; the watcher retries by itself instead.
     */
    fun enqueue(ctx: Context) {
        try {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("sync", ExistingWorkPolicy.REPLACE, req)
        } catch (e: IllegalStateException) { Log.w(TAG, "cannot schedule upload here: $e") }
    }
}

class SyncWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val sent = ClipRepo.flush(applicationContext)
        ClipRepo.collect(applicationContext)
        return if (sent == ClipRepo.Flush.RETRY) Result.retry() else Result.success()   // REVOKED: retrying cannot help
    }
}
