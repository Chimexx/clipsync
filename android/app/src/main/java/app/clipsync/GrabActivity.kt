package app.clipsync

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import kotlin.concurrent.thread

/**
 * Transparent: reads the clipboard once it has focus and closes at once. Sending and fetching go on in the
 * background, so a slow network never leaves an invisible window that swallows touches.
 */
class GrabActivity : Activity() {
    private var handled = false

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        val text = ClipRepo.readLocal(this).text // must happen on the main thread while focused
        window.decorView.performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
        finish()
        overridePendingTransition(0, 0)
        val app = applicationContext
        thread {
            if (text != null) ClipRepo.queue(app, text)
            // Also scheduled as a job, in case Android stops this process now that nothing is on screen.
            ClipRepo.enqueue(app)
            ClipRepo.flush(app)
            ClipRepo.collect(app)
        }
    }
}
