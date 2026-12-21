package app.clipsync

import android.app.Activity
import android.os.Bundle

/**
 * Transparent. Android 13+ shows its "Allow access to logs?" prompt only for an app that is on top, so the
 * watcher opens this when it has lost log access (after a reboot, or when Android stopped it). It asks the
 * watcher to connect, Android's prompt appears over it, and it closes when the prompt is answered.
 */
class LogAccessActivity : Activity() {
    private var asked = false
    private val giveUp = Runnable { finish() }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
    }

    override fun onResume() {
        super.onResume()
        if (asked) { finish(); return }   // back from Android's prompt
        asked = true
        ClipWatchService.restartLogs(this)
        window.decorView.postDelayed(giveUp, 5_000)   // no prompt came: do not sit invisibly over the screen
    }

    override fun onPause() {
        window.decorView.removeCallbacks(giveUp)
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        finish()
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }
}
