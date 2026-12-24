package app.clipsync

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import kotlin.concurrent.thread

/** "Send to Mac" in the text-selection menu and the share sheet. Gets the text directly, without the clipboard. */
class SendActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = when (intent?.action) {
            Intent.ACTION_PROCESS_TEXT -> intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
            Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
            else -> null
        }?.toString()
        val app = applicationContext
        if (!text.isNullOrBlank()) thread {
            val queued = ClipRepo.queue(app, text, force = true)
            mainExecutorCompat { Toast.makeText(app, if (queued) "Sent to Mac" else "Not sent: pair ClipSync first, or the text is too long", Toast.LENGTH_SHORT).show() }
            if (queued) { ClipRepo.enqueue(app); ClipRepo.flush(app) }
        }
        finish()
    }

    private fun mainExecutorCompat(block: () -> Unit) { android.os.Handler(android.os.Looper.getMainLooper()).post(block) }
}
