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
    private var logcat: Process? = null
    private var overlay: View? = null
    private var lastGrab = 0L
    @Volatile private var running = false
    private var socket: WebSocket? = null
    private var socketDelay = 2_000L
    private val http = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()

    private val listener = ClipboardManager.OnPrimaryClipChangedListener { scheduleGrab() }
    private val beat = object : Runnable {
        override fun run() {
            Cfg.of(this@ClipWatchService).beat = System.currentTimeMillis()
            main.postDelayed(this, 60_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Clipboard watcher", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_clip).setContentTitle("ClipSync").setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(ID, n)
        cm = getSystemService(ClipboardManager::class.java).also { it.addPrimaryClipChangedListener(listener) }
        running = true
        beat.run()
        Log.i(TAG, "watcher started; READ_LOGS=${checkSelfPermission(android.Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED} overlay=${Settings.canDrawOverlays(this)}")
        startLogcat()
        openSocket()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        cm?.removePrimaryClipChangedListener(listener)
        main.removeCallbacksAndMessages(null)
        logcat?.destroy()
        socket?.cancel()
        removeOverlay()
        Log.i(TAG, "watcher stopped")
        Cfg.of(this).beat = 0
        super.onDestroy()
    }

    // ---- triggers ----------------------------------------------------------
    private fun startLogcat() {
        if (checkSelfPermission(android.Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "logcat reader not started: READ_LOGS not granted"); return
        }
        Thread({
            try {
                val p = ProcessBuilder("logcat", "-v", "brief", "-T", "1", "ClipboardService:*", "*:S").redirectErrorStream(true).start()
                logcat = p
                Log.i(TAG, "logcat reader started (on Android 13+ you must tap Allow on the log-access prompt)")
                var first = true
                p.inputStream.bufferedReader().useLines { lines ->
                    for (l in lines) {
                        if (!running) break
                        if (first) { first = false; Log.i(TAG, "logcat reader is receiving lines") }
                        if (l.contains("Denying clipboard access to $packageName")) scheduleGrab()
                    }
                }
                Log.w(TAG, "logcat reader ended, exit=${runCatching { p.waitFor() }.getOrNull()}")
            } catch (e: Exception) { Log.w(TAG, "logcat reader failed: $e") }
        }, "logcat-watch").apply { isDaemon = true }.start()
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
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { retrySocket() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { Log.w(TAG, "relay socket failed: ${t.message}"); retrySocket() }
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
        fun isAlive(ctx: Context): Boolean = System.currentTimeMillis() - Cfg.of(ctx).beat < 150_000
    }
}
