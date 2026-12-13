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
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat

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
        startLogcat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        cm?.removePrimaryClipChangedListener(listener)
        main.removeCallbacksAndMessages(null)
        logcat?.destroy()
        removeOverlay()
        Cfg.of(this).beat = 0
        super.onDestroy()
    }

    // ---- triggers ----------------------------------------------------------
    private fun startLogcat() {
        if (checkSelfPermission(android.Manifest.permission.READ_LOGS) != PackageManager.PERMISSION_GRANTED) return
        Thread({
            try {
                val p = ProcessBuilder("logcat", "-v", "brief", "-T", "1", "ClipboardService:*", "*:S").redirectErrorStream(true).start()
                logcat = p
                p.inputStream.bufferedReader().useLines { lines ->
                    for (l in lines) {
                        if (!running) break
                        if (l.contains("Denying clipboard access to $packageName")) scheduleGrab()
                    }
                }
            } catch (_: Exception) { /* logcat gone; the listener still works */ }
        }, "logcat-watch").apply { isDaemon = true }.start()
    }

    private fun scheduleGrab() {
        main.removeCallbacks(grab)
        main.postDelayed(grab, 300)
    }

    private val grab = Runnable { grabNow() }

    // ---- overlay read ------------------------------------------------------
    private fun grabNow() {
        val now = System.currentTimeMillis()
        if (now - lastGrab < 400 || overlay != null) return
        if (!Settings.canDrawOverlays(this)) return
        lastGrab = now
        val v = View(this)
        val lp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, // focusable: no NOT_FOCUSABLE
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START; alpha = 0f }
        var read = false
        v.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            if (focused && !read) {
                read = true
                val text = ClipRepo.readLocal(this)
                removeOverlay()
                if (text != null) Thread { ClipRepo.send(applicationContext, text); ClipRepo.collect(applicationContext) }.start()
            }
        }
        try {
            getSystemService(WindowManager::class.java).addView(v, lp)
            overlay = v
            main.postDelayed({ if (overlay === v) removeOverlay() }, 1500) // never leave it up
        } catch (_: Exception) { overlay = null }
    }

    private fun removeOverlay() {
        overlay?.let { try { getSystemService(WindowManager::class.java).removeView(it) } catch (_: Exception) {} }
        overlay = null
    }

    companion object {
        private const val CHANNEL = "watch"
        private const val ID = 1

        fun start(ctx: Context) {
            try { ContextCompat.startForegroundService(ctx, Intent(ctx, ClipWatchService::class.java)) } catch (_: Exception) { /* background start refused */ }
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, ClipWatchService::class.java)) }
        fun isAlive(ctx: Context): Boolean = System.currentTimeMillis() - Cfg.of(ctx).beat < 150_000
    }
}
