package app.clipsync

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the real watcher on a device: a clip is set while ClipSync is in the background, a "Copied" message is
 * announced, and the watcher has to read the clip and survive. The relay address leads nowhere on purpose.
 */
@RunWith(AndroidJUnit4::class)
class AutoModeTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx: Context = inst.targetContext
    // By default a UiAutomation switches all accessibility services off.
    private val ua: UiAutomation = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    private fun shell(cmd: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(ua.executeShellCommand(cmd)).bufferedReader().use { it.readText().trim() }

    private fun waitFor(what: String, ms: Long = 20_000, ok: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + ms
        while (!ok()) {
            if (SystemClock.elapsedRealtime() > end) throw AssertionError(
                "timed out: $what\nactivity:\n${Cfg.of(ctx).activity}\nlog:\n${shell("logcat -d -t 400 ClipSync:V AndroidRuntime:E *:S")}")
            SystemClock.sleep(200)
        }
    }

    private fun watcherPid() = shell("pidof app.clipsync:watch")

    private fun connected() = ctx.getSystemService(AccessibilityManager::class.java)
        .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        .any { it.resolveInfo.serviceInfo.name == ClipAccessService::class.java.name }

    @Before fun setUp() {
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard"); shell("input keyevent KEYCODE_HOME")
        Db.of(ctx).wipe()
        Crypto.installKeys(ByteArray(32) { it.toByte() })
        Cfg.of(ctx).apply { relay = "http://127.0.0.1:9"; user = "0".repeat(32); device = "1".repeat(32); token = "t"; auto = true }
        shell("settings put secure enabled_accessibility_services app.clipsync/app.clipsync.ClipAccessService")
        shell("settings put secure accessibility_enabled 1")
        waitFor("accessibility service connects") { connected() }
        waitFor("watcher runs") { Cfg.of(ctx).beat > 0 }
    }

    @After fun tearDown() { shell("settings delete secure enabled_accessibility_services") }

    private fun copy(text: String, fromMac: Boolean = false) {
        val clip = ClipData.newPlainText("test", text)
        if (fromMac) clip.description.extras = PersistableBundle().apply { putBoolean(ClipRepo.MARKER, true) }
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        @Suppress("DEPRECATION")
        val e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED)
        e.packageName = ctx.packageName; e.className = "android.widget.Toast"; e.text.add("Copied to clipboard")
        ctx.getSystemService(AccessibilityManager::class.java).sendAccessibilityEvent(e)
    }

    private fun sent(text: String) = Db.of(ctx).history().count { it.text == text && it.dir == "out" }

    @Test fun copiesInTheBackgroundAreReadAndTheWatcherSurvives() {
        val pid = watcherPid()
        assertTrue("watcher process is running", pid.isNotEmpty())
        for (i in 1..4) {
            copy("copy number $i")
            waitFor("copy $i is queued") { sent("copy number $i") == 1 }
            SystemClock.sleep(1_000)
            assertEquals("the watcher did not crash", pid, watcherPid())
        }
        assertEquals(4, Db.of(ctx).outbox().size)
    }

    @Test fun aClipFromTheMacIsNotSentBackAndTheWatcherSurvives() {
        val pid = watcherPid()
        copy("from the mac", fromMac = true)
        waitFor("clip was looked at") { Cfg.of(ctx).activity.contains("Skipped") }
        SystemClock.sleep(2_000)
        assertEquals("the watcher did not crash", pid, watcherPid())
        assertFalse(sent("from the mac") > 0)
        assertTrue("still connected", connected())
    }
}
