package app.clipsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * Auto mode. Runs in the :watch process with no UI code.
 *
 * Android only lets the focused app read the clipboard. When the clipboard changes (listener) or
 * Android logs that it refused us (logcat, needs READ_LOGS), we show a 1-pixel focusable overlay
 * for a moment so we are "focused", read the clip, and remove the overlay.
 *
 * The foreground-service notification is never shown on Android 13+ because the app does not
 * hold POST_NOTIFICATIONS.
 */
class ClipWatchService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var cm: ClipboardManager? = null
    private var overlay: View? = null
    private var lastGrab = 0L
    @Volatile private var running = false
    private var socket: WebSocket? = null
    private var socketDelay = 2_000L
    // Log reader state (see ensureLogReader)
    @Volatile private var logProc: Process? = null
    @Volatile private var logGen = 0
    @Volatile private var logRetries = 0
    private val http = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()

    private val listener = ClipboardManager.OnPrimaryClipChangedListener { scheduleGrab() }
    private val beat = object : Runnable {
        override fun run() {
            val cfg = Cfg.of(this@ClipWatchService)
            cfg.beat = System.currentTimeMillis()
            Thread { cfg.logOk = logAccessWorks() }.start()
            main.postDelayed(this, 60_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Clipboard watcher", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_clip).setContentTitle("ClipSync").setOngoing(true).build()
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(ID, n)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground refused: $e"); stopSelf(); return
        }
        cm = getSystemService(ClipboardManager::class.java).also { it.addPrimaryClipChangedListener(listener) }
        running = true
        beat.run()
        Log.i(TAG, "watcher started; READ_LOGS=${checkSelfPermission(android.Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED} overlay=${Settings.canDrawOverlays(this)}")
        openSocket()
    }

    /** Called on every start request: from the app opening, the watchdog, boot, and the "Fix" button. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) ensureLogReader(force = intent?.action == ACTION_RESTART_LOGS)
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        cm?.removePrimaryClipChangedListener(listener)
        main.removeCallbacksAndMessages(null)
        synchronized(this) { logGen++; logProc?.destroy(); logProc = null }
        socket?.cancel()
        http.dispatcher.cancelAll(); http.connectionPool.evictAll()
        removeOverlay()
        Log.i(TAG, "watcher stopped")
        Cfg.of(this).beat = 0
        super.onDestroy()
    }

    // ---- triggers ----------------------------------------------------------
    // The reliable trigger is the system log: when another app sets the clipboard, Android logs
    // "Denying clipboard access to <our package>" because we are not focused. (The clipboard listener
    // alone is not delivered to a background app.) Reading logs needs READ_LOGS plus, on Android 13+,
    // the user's one-time approval each time the reader starts. If that approval is missed, the
    // reader receives nothing and stays silent forever, so it is checked and restarted here.

    /** True if we can see system-process log lines. Without approval Android hides everything but our own. */
    private fun logAccessWorks(): Boolean = try {
        if (checkSelfPermission(android.Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) false else {
            val p = ProcessBuilder("logcat", "-d", "-b", "system", "-t", "5").redirectErrorStream(true).start()
            var text = ""
            val t = Thread { text = p.inputStream.bufferedReader().readText() }
            t.start(); t.join(6000)
            if (t.isAlive) { p.destroy(); false } else text.lineSequence().any { it.isNotBlank() && !it.startsWith("-----") }
        }
    } catch (e: Exception) { false }

    private fun ensureLogReader(force: Boolean) {
        Thread {
            val ok = logAccessWorks()
            Cfg.of(this).logOk = ok
            val alive = logProc?.isAlive == true
            Log.i(TAG, "log reader check: access=$ok readerAlive=$alive force=$force")
            if (force) logRetries = 0
            if (force || !alive || !ok) restartLogReader()
        }.start()
    }

    @Synchronized private fun restartLogReader() {
        logProc?.destroy(); logProc = null
        val gen = ++logGen
        Thread({ runLogReader(gen) }, "logcat-watch").apply { isDaemon = true }.start()
    }

    private fun runLogReader(gen: Int) {
        if (checkSelfPermission(android.Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "log reader not started: READ_LOGS not granted"); return
        }
        try {
            val p = ProcessBuilder("logcat", "-v", "brief", "-T", "1", "ClipboardService:*", "*:S").redirectErrorStream(true).start()
            synchronized(this) { if (gen != logGen) { p.destroy(); return }; logProc = p }
            Log.i(TAG, "log reader started (Android 13+: tap Allow on the log-access prompt)")
            p.inputStream.bufferedReader().useLines { lines ->
                for (l in lines) {
                    if (!running || gen != logGen) break
                    logRetries = 0
                    if (l.contains("Denying clipboard access to $packageName")) scheduleGrab()
                }
            }
            Log.w(TAG, "log reader ended, exit=${runCatching { p.waitFor() }.getOrNull()}")
        } catch (e: Exception) { Log.w(TAG, "log reader failed: $e") }
        // Self-heal a few times (each restart can re-show Android's approval prompt), then wait for the user.
        if (running && gen == logGen && logRetries < 3) {
            logRetries++
            main.postDelayed({ if (running && gen == logGen) restartLogReader() }, 30_000L * logRetries)
        }
    }

    // ---- live connection to the relay: Mac copies arrive without opening the app -----
    private fun openSocket() {
        if (!running) return
        val cfg = Cfg.of(this)
        val relay = cfg.relay; val user = cfg.user; val token = cfg.token
        if (relay == null || user == null || token == null) { main.postDelayed({ openSocket() }, 30_000); return }
        val req = Request.Builder()
            .url(relay.trimEnd('/') + "/v1/connect")
            .header("x-user", user).header("authorization", "Bearer $token").build()
        socket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { socketDelay = 2_000; Log.i(TAG, "relay socket open"); pull() }
            override fun onMessage(webSocket: WebSocket, text: String) { Log.i(TAG, "relay socket: clip waiting"); pull() }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { if (webSocket === socket) retrySocket() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "relay socket failed: ${t.message}"); if (webSocket === socket) retrySocket()
            }
        })
    }

    private fun retrySocket() {
        if (!running) return
        main.postDelayed({ openSocket() }, socketDelay)
        socketDelay = minOf(socketDelay * 2, 60_000)
    }

    private fun pull() {
        val app = applicationContext
        Thread { ClipRepo.flush(app); val n = ClipRepo.collect(app); Log.i(TAG, "pulled $n clip(s) from relay") }.start()
    }

    private fun scheduleGrab() {
        Log.i(TAG, "clipboard event, will try to read")
        main.removeCallbacks(grab)
        main.postDelayed(grab, 300)
    }

    private val grab = Runnable { grabNow() }

    // ---- overlay read ------------------------------------------------------
    /** Invisible 1-px window; reports when Android gives it input focus. */
    private inner class FocusView(ctx: Context, val onFocus: () -> Unit) : View(ctx) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            Log.i(TAG, "overlay window focus=$hasWindowFocus")
            if (hasWindowFocus) onFocus()
        }
    }

    private fun grabNow() {
        val now = System.currentTimeMillis()
        if (now - lastGrab < 400) { Log.i(TAG, "grab skipped: too soon"); return }
        if (overlay != null) { Log.i(TAG, "grab skipped: overlay already up"); return }
        if (!Settings.canDrawOverlays(this)) { Log.w(TAG, "overlay permission missing; cannot read clipboard"); return }
        lastGrab = now
        var read = false
        val v = FocusView(this) {
            if (!read) {
                read = true
                val text = ClipRepo.readLocal(this)
                removeOverlay()
                Log.i(TAG, "clip ${if (text == null) "not readable/empty/ours/sensitive" else "read, ${text.length} chars"}")
                if (text != null) Thread {
                    val sent = ClipRepo.send(applicationContext, text)
                    Log.i(TAG, "send -> $sent")
                    ClipRepo.collect(applicationContext)
                }.start()
            }
        }
        val lp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Focusable on purpose (no FLAG_NOT_FOCUSABLE) so Android treats us as the focused app.
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START; title = "ClipSync-grab" }
        try {
            getSystemService(WindowManager::class.java).addView(v, lp)
            overlay = v
            Log.i(TAG, "overlay added, waiting for focus")
            main.postDelayed({
                if (overlay === v) { Log.w(TAG, "overlay never got focus within 2.5 s; removing"); removeOverlay() }
            }, 2500)
        } catch (e: Exception) {
            Log.w(TAG, "could not add overlay: $e"); overlay = null
        }
    }

    private fun removeOverlay() {
        overlay?.let { try { getSystemService(WindowManager::class.java).removeView(it) } catch (_: Exception) {} }
        overlay = null
    }

    companion object {
        private const val TAG = "ClipSync"
        private const val CHANNEL = "watch"
        private const val ID = 1

        fun start(ctx: Context) {
            try { ContextCompat.startForegroundService(ctx, Intent(ctx, ClipWatchService::class.java)) }
            catch (e: Exception) { Log.w(TAG, "could not start watcher: $e") }
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, ClipWatchService::class.java)) }

        const val ACTION_RESTART_LOGS = "app.clipsync.RESTART_LOGS"

        /** Restart the log reader (re-shows Android's log-access prompt). Starts the watcher if needed. */
        fun restartLogs(ctx: Context) {
            try { ContextCompat.startForegroundService(ctx, Intent(ctx, ClipWatchService::class.java).setAction(ACTION_RESTART_LOGS)) }
            catch (e: Exception) { Log.w(TAG, "could not restart log reader: $e") }
        }
        fun isAlive(ctx: Context): Boolean = System.currentTimeMillis() - Cfg.of(ctx).beat < 150_000
    }
}
