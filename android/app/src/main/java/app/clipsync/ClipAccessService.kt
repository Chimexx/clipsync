package app.clipsync

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager

/**
 * The preferred way to notice copies: needs no adb and no log access, and Android starts it again by itself after a
 * reboot. It only gets events (toasts, taps), never screen content: canRetrieveWindowContent is off.
 *
 * Same process as [ClipWatchService], which does the reading and sending. This service holds a binding to it, so
 * Android keeps both alive, and lends it an overlay window that needs no "draw over other apps" permission.
 */
class ClipAccessService : AccessibilityService() {
    private var held = false
    private var copyLabels = emptyList<String>()
    private var ownName = "ClipSync"

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {}
        override fun onServiceDisconnected(name: ComponentName?) {}
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "accessibility service connected")
        try {
            copyLabels = listOf(android.R.string.copy, android.R.string.cut, android.R.string.copyUrl).map { getString(it) }
            ownName = getString(R.string.app_name)
            if (Cfg.of(this).auto) hold()
        } catch (e: Exception) { Log.w(TAG, "accessibility setup: $e") }
    }

    /** Runs the watcher and keeps it running. Binding, unlike starting, is always allowed from the background. */
    fun hold() {
        if (held) return
        held = bindService(Intent(this, ClipWatchService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    fun release() {
        if (!held) return
        held = false
        try { unbindService(connection) } catch (e: IllegalArgumentException) { Log.w(TAG, "unbind: $e") }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !held) return
        try {
            val kind = when (event.eventType) {
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> CopySignals.Event.MESSAGE
                AccessibilityEvent.TYPE_VIEW_CLICKED -> CopySignals.Event.CLICK
                else -> CopySignals.Event.OTHER
            }
            val texts = (event.text.orEmpty() + event.contentDescription).mapNotNull { it?.toString() }
            val signal = CopySignals.detect(
                kind, event.packageName?.toString().orEmpty(), event.parcelableData is Notification, texts, copyLabels, ownName,
            ) ?: return
            ClipWatchService.instance?.onCopySignal(signal)
        } catch (e: Exception) { Log.w(TAG, "accessibility event: $e") }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        shutDown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutDown()
        super.onDestroy()
    }

    private fun shutDown() {
        release()
        if (instance === this) { instance = null; Log.i(TAG, "accessibility service disconnected") }
    }

    companion object {
        private const val TAG = "ClipSync"

        /** The connected service, in the :watch process only. */
        var instance: ClipAccessService? = null
            private set

        /** Whether the user has turned it on. Android may still have stopped it, see [running]. Works in any process. */
        fun enabled(ctx: Context): Boolean =
            Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty().split(':')
                .any { ComponentName.unflattenFromString(it) == ComponentName(ctx, ClipAccessService::class.java) }

        /** Whether it is on and really connected. Works in any process. */
        fun running(ctx: Context): Boolean = ctx.getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).orEmpty()
            .any { it.resolveInfo?.serviceInfo?.let { s -> s.packageName == ctx.packageName && s.name == ClipAccessService::class.java.name } == true }
    }
}
