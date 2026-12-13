package app.clipsync

import android.app.Activity
import android.os.Bundle
import android.view.HapticFeedbackConstants

/** Transparent: reads the clipboard once it has focus, sends it, pulls anything from the Mac, closes. */
class GrabActivity : Activity() {
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        val text = ClipRepo.readLocal(this) // must happen on the main thread while focused
        val app = applicationContext
        Thread {
            val sent = text?.let { ClipRepo.send(app, it) } ?: false
            val got = ClipRepo.collect(app)
            runOnUiThread {
                if (sent || got > 0) window.decorView.performHapticFeedback((if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY))
                finish()
                overridePendingTransition(0, 0)
            }
        }.start()
    }
}
