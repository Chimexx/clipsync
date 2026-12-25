package app.clipsync

import app.clipsync.CopySignals.Event
import app.clipsync.CopySignals.Signal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CopySignalsTest {
    private fun d(e: Event, pkg: String, text: String, notification: Boolean = false) =
        CopySignals.detect(e, pkg, notification, listOf(text), listOf("Copier", "Couper"), "ClipSync")

    @Test fun samsungToastInAnyLanguage() {
        assertEquals(Signal.MESSAGE, d(Event.MESSAGE, "com.android.systemui", "Copied to clipboard."))
        assertEquals(Signal.MESSAGE, d(Event.MESSAGE, "com.android.systemui", "Leikepöydälle"))
    }

    @Test fun toastsOfOtherAppsNeedTheWord() {
        assertEquals(Signal.MESSAGE, d(Event.MESSAGE, "com.android.chrome", "Link copied"))
        assertNull(d(Event.MESSAGE, "com.android.chrome", "Download started"))
    }

    @Test fun notificationsAndOurOwnReadAreIgnored() {
        assertNull(d(Event.MESSAGE, "com.whatsapp", "I copied you in", notification = true))
        assertNull(d(Event.MESSAGE, "com.android.systemui", "ClipSync pasted from your clipboard"))
    }

    @Test fun clicks() {
        assertEquals(Signal.CLICK, d(Event.CLICK, "x", "Copy"))
        assertEquals(Signal.CLICK, d(Event.CLICK, "x", "Copy link"))
        assertEquals(Signal.CLICK, d(Event.CLICK, "x", "Copier"))
        assertNull(d(Event.CLICK, "x", "Copyright notice"))
        assertNull(d(Event.CLICK, "x", "Paste"))
        assertNull(d(Event.CLICK, "x", "Copy that, see you at eight at the usual place then"))
    }

    @Test fun windows() {
        assertNull(d(Event.OTHER, "com.android.systemui", "Notification shade."))
        assertEquals(Signal.MESSAGE, d(Event.OTHER, "com.android.systemui", "Text copied"))
    }
}
