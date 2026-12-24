package app.clipsync

import android.Manifest
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.Network
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Auto mode. Runs in the :watch process with no UI code.
 *
 * Android only lets the focused app read the clipboard. When the clipboard changes (listener) or
 * Android logs that it refused us (logcat, needs READ_LOGS), we show a 1-pixel focusable overlay
 * for a moment so we are "focused", read the clip, and remove the overlay.
 *
 * A crash here is worse than it looks: Android restarts the service, but in the background, where it cannot
 * regain log access. So nothing may throw out of a callback or thread (see [safely]).
 *
 * State is touched on the main thread only, except where marked @Volatile.
 *
 * The foreground-service notification is never shown on Android 13+ because the app does not
 * hold POST_NOTIFICATIONS.
 */
class ClipWatchService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var cm: ClipboardManager? = null
    @Volatile private var running = false

    /** Encrypting and storing clips. Separate from [net] so that a slow upload never delays the next copy. */
    private val work = Executors.newSingleThreadExecutor()
    private val net = Executors.newSingleThreadScheduledExecutor()

    private inline fun safely(what: String, block: () -> Unit) {
        try { block() } catch (e: Exception) { Log.w(TAG, "$what failed: $e") }
    }

    private val listener = ClipboardManager.OnPrimaryClipChangedListener { requestGrab(fresh = true) }

    /** From [ClipAccessService]. After a tap on "Copy" the app may need a moment to fill the clipboard, so look twice. */
    fun onCopySignal(s: CopySignals.Signal) =
        if (s == CopySignals.Signal.CLICK) requestGrab(fresh = true, delay = 500, again = true) else requestGrab(fresh = true, delay = 200)

    private fun note(line: String) { Log.i(TAG, line); safely("note") { Cfg.of(this).note(line) } }

    private val beat = object : Runnable {
        override fun run() {
            safely("heartbeat") {
                Cfg.of(this@ClipWatchService).beat = System.currentTimeMillis()
                checkLogReader(fromCommand = false)
            }
            main.postDelayed(this, 60_000)
        }
    }

    private val binder = Binder()
    override fun onBind(intent: Intent?): IBinder = binder   // ClipAccessService binds only to keep us running

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Clipboard watcher", NotificationManager.IMPORTANCE_MIN))
        if (!goForeground() && ClipAccessService.instance == null) { stopSelf(); return }
        running = true
        instance = this
        cm = getSystemService(ClipboardManager::class.java).also { it.addPrimaryClipChangedListener(listener) }
        safely("screen receiver") {
            val f = IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_ON) }
            ContextCompat.registerReceiver(this, screen, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        safely("network callback") {
            val conn = getSystemService(ConnectivityManager::class.java)
            network = conn.activeNetwork
            conn.registerDefaultNetworkCallback(networkCallback)
        }
        Log.i(TAG, "watcher started; READ_LOGS=${logsGranted()} overlay=${Settings.canDrawOverlays(this)}")
        openSocket()
        sync()
        main.postDelayed(beat, 2_000)
    }

    private fun goForeground(): Boolean {
        val n = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_clip).setContentTitle("ClipSync").setOngoing(true).build()
        return try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(ID, n)
            true
        } catch (e: Exception) { Log.w(TAG, "startForeground refused: $e"); false }
    }

    /** Called on every start request: from the app opening, the watchdog, boot, and the "Fix" button. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!running) return START_NOT_STICKY
        goForeground()   // every startForegroundService() call has to be answered with this, or Android crashes the app
        var keep = true
        safely("start command") {
            val cfg = Cfg.of(this)
            keep = cfg.auto && intent?.action != ACTION_STOP
            if (keep) {
                cfg.beat = System.currentTimeMillis()
                if (intent?.action == ACTION_RECONNECT) { reconnectSocket(); sync() }
                val force = intent?.action == ACTION_RESTART_LOGS
                checkLogReader(fromCommand = true, force = force)
                // If the user has just tapped "Don't allow", Android repeats that answer for a minute without asking. Try once more after it.
                if (force) main.postDelayed({ safely("log retry") { checkLogReader(fromCommand = true, force = true) } }, LogAccessPolicy.DECISION_CACHE_MS + 1_000)
            }
        }
        if (!keep) {
            ClipAccessService.instance?.release()   // a bound service does not stop
            stopSelf(); return START_NOT_STICKY
        }
        safely("hold") { ClipAccessService.instance?.hold() }
        return START_STICKY
    }

    override fun onDestroy() {
        val wasRunning = running
        if (instance === this) instance = null
        running = false
        main.removeCallbacksAndMessages(null)
        if (wasRunning) {
            safely("cleanup") { cm?.removePrimaryClipChangedListener(listener) }
            safely("cleanup") { unregisterReceiver(screen) }
            safely("cleanup") { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback) }
        }
        reader?.shut(); reader = null
        socket?.cancel(); socket = null
        removeOverlay()
        work.shutdown()        // lets a clip that was just read reach the outbox
        net.shutdownNow()
        Log.i(TAG, "watcher stopped")
        safely("cleanup") { Cfg.of(this).apply { beat = 0; logOk = false } }
        super.onDestroy()
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            // Handler timers stand still while the phone sleeps, so catch up now.
            if (socket == null) reconnectSocket()
            sync()
            if (intent.action == Intent.ACTION_USER_PRESENT) {
                if (grabWanted) requestGrab(grabFresh, 1_000)
                main.postDelayed({ safely("unlock check") { checkLogReader(fromCommand = false) } }, 2_000)
            }
        }
    }

    // ---- triggers ----------------------------------------------------------
    // The reliable trigger is the system log: when another app sets the clipboard, Android logs
    // "Denying clipboard access to <our package>" because we are not focused. (The clipboard listener
    // alone is not delivered to a background app.) Reading logs needs READ_LOGS plus, on Android 13+,
    // the user's approval each time the reader starts. LogAccessPolicy has the rules; the important one
    // is that a reader that works must be left alone, and that testing access by opening a second
    // connection is itself a new request.

    private var reader: LogReader? = null

    private fun logsGranted() = checkSelfPermission(Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED

    /** True while one of our activities is on screen (they live in the main process). */
    private fun onTop(): Boolean = getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty().any {
        it.uid == applicationInfo.uid && it.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun checkLogReader(fromCommand: Boolean, force: Boolean = false) {
        if (!running) return
        if (ClipAccessService.instance != null) return   // copies are noticed without the log; never prompt for it
        val cfg = Cfg.of(this)
        val r = reader
        val top = onTop()
        val ok = r != null && r.alive && (r.approved || Build.VERSION.SDK_INT < 33)
        if (cfg.logOk != ok) cfg.logOk = ok
        if (top && !fromCommand) return   // do not nag on a timer while the user is in the app
        val action = LogAccessPolicy.decide(LogAccessPolicy.State(
            sdk = Build.VERSION.SDK_INT, granted = logsGranted(),
            alive = r?.alive == true, approved = r?.approved == true,
            ageMs = if (r == null) 0 else SystemClock.elapsedRealtime() - r.startedAt,
            onTop = top,
            canPrompt = cfg.paired && Settings.canDrawOverlays(this) && unlocked() && System.currentTimeMillis() >= cfg.nextPromptAt,
            force = force,
        ))
        if (action != LogAccessPolicy.Action.NONE || !ok) Log.i(TAG, "log reader check: working=$ok onTop=$top force=$force -> $action")
        when (action) {
            LogAccessPolicy.Action.NONE -> {}
            LogAccessPolicy.Action.START -> {
                r?.shut()
                reader = LogReader().also { it.start() }
            }
            LogAccessPolicy.Action.PROMPT -> {
                cfg.nextPromptAt = System.currentTimeMillis() + PROMPT_AGAIN_MS   // shortened once access is granted
                // Allowed from the background because the app holds "draw over other apps".
                startActivity(Intent(this, LogAccessActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
            }
        }
    }

    /** One `logcat` process and the thread that reads it. */
    private inner class LogReader : Thread("logcat-watch") {
        val startedAt = SystemClock.elapsedRealtime()
        @Volatile var approved = false; private set
        @Volatile private var ended = false
        @Volatile private var proc: Process? = null
        val alive: Boolean get() = !ended

        init { isDaemon = true }

        fun shut() { ended = true; proc?.destroy() }

        override fun run() {
            try {
                // From now on only: older lines would make us send whatever is on the clipboard as if it were new.
                val since = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                val p = ProcessBuilder(
                    "logcat", "-v", "brief", "-T", since,
                    "ClipboardService:*", "ActivityTaskManager:I", "LogcatManagerService:D", "*:S",
                ).redirectErrorStream(true).start()
                proc = p
                if (ended) { p.destroy(); return }
                Log.i(TAG, "log reader started")
                p.inputStream.bufferedReader().use { input ->
                    while (!ended) {
                        val l = input.readLine() ?: break
                        val denial = LogLines.isDenial(l, packageName)
                        if (!approved && LogLines.provesAccess(l)) { approved = true; onApproved(this) }
                        if (denial) requestGrab(fresh = true)
                    }
                }
            } catch (e: Exception) {
                if (!ended) Log.w(TAG, "log reader failed: $e")   // destroy() from shut() also ends the read this way
            } finally {
                val unexpected = !ended
                ended = true
                proc?.destroy()
                if (unexpected && running) {
                    Log.w(TAG, "log reader ended by itself")
                    main.postDelayed({ safely("log reader restart") { checkLogReader(fromCommand = false) } }, 5_000)
                }
            }
        }
    }

    private fun onApproved(r: LogReader) = main.post {
        if (!running || r !== reader) return@post
        Log.i(TAG, "log reader is receiving system lines")
        safely("log status") {
            Cfg.of(this).apply { logOk = true; nextPromptAt = System.currentTimeMillis() + 10 * 60_000L }
        }
        requestGrab(fresh = false, delay = 1_500)   // pick up what was copied while we could not see it
    }

    // ---- live connection to the relay: Mac copies arrive without opening the app -----
    // OkHttp's own ping notices a dead connection; every other end (closing, failure) goes through socketEnded().
    private val http = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
    private var socket: WebSocket? = null
    private var socketDelay = 2_000L
    private var network: Network? = null
    private val openSocketTask = Runnable { openSocket() }

    private fun openSocket() {
        main.removeCallbacks(openSocketTask)
        if (!running || socket != null) return
        try {
            val cfg = Cfg.of(this)
            val relay = cfg.relay; val user = cfg.user; val token = cfg.token
            if (relay == null || user == null || token == null) return   // pairing sends ACTION_RECONNECT
            val req = Request.Builder()
                .url(relay.trimEnd('/') + "/v1/connect")
                .header("x-user", user).header("authorization", "Bearer $token").build()
            socket = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Log.i(TAG, "relay socket open")
                    main.post { if (webSocket === socket) { socketDelay = 2_000; safely("socket status") { Cfg.of(this@ClipWatchService).revoked = false } } }
                    sync()
                }
                override fun onMessage(webSocket: WebSocket, text: String) { Log.i(TAG, "relay socket: clip waiting"); sync() }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)   // OkHttp never reports onClosed unless we close our side too
                    socketEnded(webSocket, "closed by relay ($code $reason)", 0)
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = socketEnded(webSocket, "closed ($code)", 0)
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = socketEnded(webSocket, "failed: $t", response?.code ?: 0)
            })
        } catch (e: Exception) {
            Log.w(TAG, "could not open relay socket: $e")
            main.postDelayed(openSocketTask, 60_000)
        }
    }

    private fun socketEnded(ws: WebSocket, why: String, httpCode: Int) {
        main.post {
            if (!running || ws !== socket) return@post   // an old one we already replaced
            Log.w(TAG, "relay socket $why")
            socket = null
            if (httpCode == 401) {
                safely("socket status") { Cfg.of(this).revoked = true }
                socketDelay = 10 * 60_000L
            }
            main.removeCallbacks(openSocketTask)
            main.postDelayed(openSocketTask, socketDelay)
            if (httpCode != 401) socketDelay = minOf(socketDelay * 2, 60_000)
        }
    }

    private fun reconnectSocket() {
        val old = socket
        socket = null
        old?.cancel()
        socketDelay = 2_000
        openSocket()
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) {
            main.post {
                if (!running) return@post
                // The old connection belongs to the old network (Wi-Fi to mobile data) and would only time out.
                if (n != network || socket == null) { network = n; reconnectSocket() }
                sync()
            }
        }
        override fun onLost(n: Network) { main.post { if (n == network) network = null } }
    }

    // ---- upload and fetch, with retries ------------------------------------
    private val syncTask = Runnable { runSync() }
    @Volatile private var syncDelay = 3_000L

    private fun sync() = submitSync(0)

    private fun submitSync(delayMs: Long) {
        if (!running) return
        try { net.schedule(syncTask, delayMs, TimeUnit.MILLISECONDS) } catch (_: RejectedExecutionException) { /* stopping */ }
    }

    private var retryQueued = false   // net thread only

    private fun runSync() { safely("sync") {
        // Keep the CPU on: people often copy something and switch the screen off right away.
        val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clipsync:sync")
        wake.setReferenceCounted(false)
        safely("wake lock") { wake.acquire(60_000) }
        try {
            val sent = ClipRepo.flush(applicationContext)
            val got = ClipRepo.collect(applicationContext)
            if (got != 0 || sent != ClipRepo.Flush.DONE) Log.i(TAG, "sync: upload=$sent received=$got")
            if (sent == ClipRepo.Flush.RETRY || (got < 0 && sent != ClipRepo.Flush.REVOKED)) {
                if (!retryQueued) {
                    retryQueued = true
                    net.schedule({ retryQueued = false; runSync() }, syncDelay, TimeUnit.MILLISECONDS)
                    syncDelay = minOf(syncDelay * 2, 5 * 60_000L)
                }
            } else syncDelay = 3_000L
        } finally { safely("wake lock") { if (wake.isHeld) wake.release() } }
    } }

    // ---- overlay read ------------------------------------------------------
    // A request stays wanted until the clipboard has really been read. If the overlay cannot get focus
    // (notification shade open, screen locked) it is tried again, and at the latest on the next unlock.
    private var overlay: View? = null
    private var grabWanted = false
    private var grabFresh = false
    private var grabAgain = false
    private var grabTries = 0
    private val grab = Runnable { grabNow() }

    /** [fresh]: something was just copied. Otherwise we only look whether we missed a copy. Any thread. */
    private fun requestGrab(fresh: Boolean, delay: Long = 300, again: Boolean = false) {
        main.post {
            if (!running) return@post
            if (fresh) Log.i(TAG, "clipboard event, will try to read")
            grabWanted = true
            grabFresh = grabFresh || fresh
            grabAgain = again
            grabTries = 0
            main.removeCallbacks(grab)
            main.postDelayed(grab, delay)
        }
    }

    /** Invisible 1-px window; reports when Android gives it input focus. */
    private class FocusView(ctx: Context, val onFocus: (View) -> Unit) : View(ctx) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus) onFocus(this)
        }
    }

    private fun grabNow() {
        if (!running || !grabWanted) return
        if (overlay != null) return   // it has not read yet, so it will read the newest clip
        val canDraw = Settings.canDrawOverlays(this)
        // The accessibility window needs no permission. If it did not get focus, try the ordinary overlay every other time.
        val access = ClipAccessService.instance?.takeUnless { canDraw && grabTries % 2 == 1 }
        if (access == null && !canDraw) { note("Copy seen, but no permission to read it"); return }
        if (!unlocked()) { Log.i(TAG, "locked; will read after unlock"); return }
        var reading = false
        val v = FocusView(access ?: this) { view ->
            // Not right here: Android is still in the middle of handling the focus change, and closing the window
            // inside that call crashes the process.
            if (!reading) { reading = true; main.post { readWhileFocused(view, 0) } }
        }
        val lp = WindowManager.LayoutParams(
            1, 1,
            if (access != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Focusable on purpose (no FLAG_NOT_FOCUSABLE) so Android treats us as the focused app.
            // ALT_FOCUSABLE_IM leaves the keyboard with the app below, so it stays open while we look.
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START; title = "ClipSync-grab" }
        try {
            v.context.getSystemService(WindowManager::class.java).addView(v, lp)
            overlay = v
            main.postDelayed({ if (overlay === v) { removeOverlay(); retryGrab("Copy seen, but Android gave no focus to read it") } }, 1_500)
        } catch (e: Exception) {
            overlay = null
            retryGrab("could not add overlay: $e")
        }
    }

    private fun readWhileFocused(v: View, attempt: Int) {
        if (overlay !== v) return
        val cfg = Cfg.of(this)
        val clip = ClipRepo.readLocal(v.context, runCatching { cfg.clipStamp }.getOrDefault(0))
        if (!clip.visible && attempt < 4) {   // the clipboard service can learn about our focus slightly later than we do
            main.postDelayed({ readWhileFocused(v, attempt + 1) }, 80)
            return
        }
        removeOverlay()
        if (!clip.visible) {
            if (grabTries >= 3) grabWanted = false   // it really is empty; do not try again on every unlock
            retryGrab("Copy seen, but the clipboard was empty or not readable")
            return
        }
        if (clip.unchanged && grabAgain) {   // "Copy" was tapped, but nothing is there yet
            grabAgain = false
            main.removeCallbacks(grab); main.postDelayed(grab, 1_200)
            return
        }
        val fresh = grabFresh
        grabWanted = false; grabFresh = false
        if (clip.unchanged) { Log.i(TAG, "nothing new on the clipboard"); return }
        safely("clip stamp") { cfg.clipStamp = clip.stamp }
        val text = clip.text
        if (text == null) note("Skipped a clip: not text, private, or from the Mac")
        if (text != null) try {
            work.execute {
                val queued = ClipRepo.queue(applicationContext, text, catchUp = !fresh)
                note(if (queued) "Copy read, sending (${text.length} characters)" else "Copy read, not sent: already in sync, too long or not paired")
                if (queued) sync()
            }
        } catch (_: RejectedExecutionException) { /* stopping */ }
    }

    private fun retryGrab(why: String) {
        val delay = listOf(1_000L, 3_000L, 8_000L).getOrNull(grabTries++)
        if (delay == null) note(why) else Log.w(TAG, "$why; retrying")
        if (delay != null) { main.removeCallbacks(grab); main.postDelayed(grab, delay) }
    }

    private fun removeOverlay() {
        val v = overlay ?: return
        overlay = null
        safely("overlay removal") { v.context.getSystemService(WindowManager::class.java).removeView(v) }
    }

    companion object {
        private const val TAG = "ClipSync"
        private const val CHANNEL = "watch"
        private const val ID = 1

        /** The running watcher, in the :watch process only. */
        var instance: ClipWatchService? = null
            private set

        /** After an unanswered or refused log-access prompt, do not bring it up again by ourselves for this long. */
        private const val PROMPT_AGAIN_MS = 6 * 3600_000L

        private const val ACTION_RESTART_LOGS = "app.clipsync.RESTART_LOGS"
        private const val ACTION_RECONNECT = "app.clipsync.RECONNECT"
        private const val ACTION_STOP = "app.clipsync.STOP"

        private fun command(ctx: Context, action: String?) {
            try { ContextCompat.startForegroundService(ctx, Intent(ctx, ClipWatchService::class.java).setAction(action)) }
            catch (e: Exception) { Log.w(TAG, "could not start watcher ($action): $e") }
        }

        fun start(ctx: Context) = command(ctx, null)

        /** Not stopService(): if the service is still starting up, that crashes the app ("did not then call startForeground"). */
        fun stop(ctx: Context) = command(ctx, ACTION_STOP)

        /** Ask for log access again (shows Android's prompt if the app is on screen). Starts the watcher if needed. */
        fun restartLogs(ctx: Context) = command(ctx, ACTION_RESTART_LOGS)

        /** After pairing: use the new keys and address. */
        fun reconnect(ctx: Context) = command(ctx, ACTION_RECONNECT)

        fun isAlive(ctx: Context): Boolean = System.currentTimeMillis() - Cfg.of(ctx).beat < 150_000
    }
}
