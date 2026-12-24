package app.clipsync

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.clipsync.ui.Actions
import app.clipsync.ui.App
import app.clipsync.ui.UiState
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val ui = UiState()
    private var focusedOnce = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Watchdog.schedule(this)
        setContent {
            App(
                ui,
                Actions(
                    syncNow = { sync() },
                    scanQr = { scan() },
                    setAuto = { on -> setAuto(on) },
                    unpair = { unpair() },
                    batterySettings = { batterySettings() },
                    overlaySettings = {
                        open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    },
                    accessSettings = { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                    appInfo = { open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) },
                    fixLogs = { ClipWatchService.restartLogs(this) },
                    pkg = packageName,
                ),
            )
        }
        // The watcher works in another process; look at its status and the history while we are on screen.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) { while (true) { refresh(); delay(3_000) } }
        }
    }

    /** Background work that must not take the app down: an exception in a coroutine is otherwise a crash. */
    private fun io(block: suspend () -> Unit) = lifecycleScope.launch(Dispatchers.IO) {
        try { block() } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w("ClipSync", "background work failed", e) }
    }

    /** Some phones lack some settings screens. */
    private fun open(i: Intent) {
        try { startActivity(i) } catch (e: Exception) { ui.message = "This phone does not offer that settings screen." }
    }

    override fun onResume() {
        super.onResume()
        // Auto mode is on: make sure the watcher runs. Starting an already-running service is harmless,
        // and the heartbeat can be stale right after an update or a crash, so do not trust it here.
        io {
            if (Cfg.of(applicationContext).auto) ClipWatchService.start(applicationContext)
            ClipRepo.flush(applicationContext)
            ClipRepo.collect(applicationContext)
            refresh()
        }
    }

    /** Opening the app counts as a tap: read the clip now that we are focused. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) { focusedOnce = false; return }
        if (focusedOnce) return
        focusedOnce = true
        val text = ClipRepo.readLocal(this).text ?: return
        io {
            if (ClipRepo.queue(applicationContext, text, catchUp = true)) {
                if (ClipRepo.flush(applicationContext) == ClipRepo.Flush.RETRY) ClipRepo.enqueue(applicationContext)
                refresh()
            }
        }
    }

    private fun refresh() {
        io {   // the database and the Keystore are too slow for the main thread
            val c = applicationContext
            val cfg = Cfg.of(c)
            val paired = cfg.paired; val auto = cfg.auto; val alive = ClipWatchService.isAlive(c); val logOk = cfg.logOk
            val revoked = cfg.revoked; val h = Db.of(c).history()
            val access = ClipAccessService.enabled(c); val accessRuns = ClipAccessService.running(c)
            val activity = cfg.activity; val crash = ClipApp.lastCrash(c); val mismatch = cfg.keyMismatch
            withContext(Dispatchers.Main) {
                ui.paired = paired; ui.autoOn = auto; ui.watcherAlive = alive; ui.logOk = logOk; ui.history = h
                ui.access = access; ui.accessRuns = accessRuns; ui.activity = activity; ui.crash = crash
                ui.readLogs = checkSelfPermission(android.Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED
                ui.overlay = Settings.canDrawOverlays(c)
                ui.battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
                if (paired && revoked) ui.message = REVOKED
                else if (paired && mismatch) ui.message = MISMATCH
            }
        }
    }

    private fun sync() {
        ui.message = null
        io {
            val sent = ClipRepo.flush(applicationContext)
            val n = ClipRepo.collect(applicationContext)
            if (sent == ClipRepo.Flush.RETRY) ClipRepo.enqueue(applicationContext)
            withContext(Dispatchers.Main) {
                ui.message = when {
                    sent == ClipRepo.Flush.REVOKED -> REVOKED
                    sent == ClipRepo.Flush.RETRY || n < 0 -> "Could not reach the relay. Clips will go when the connection is back."
                    n > 0 -> "Got $n clip${if (n == 1) "" else "s"} from the Mac."
                    else -> "Up to date."
                }
                refresh()
            }
        }
    }

    private fun setAuto(on: Boolean) {
        ui.autoOn = on
        io {
            Cfg.of(applicationContext).auto = on   // written before the watcher looks at it
            if (on) ClipWatchService.start(applicationContext) else ClipWatchService.stop(applicationContext)
        }
    }

    private fun batterySettings() {
        val pm = getSystemService(PowerManager::class.java)
        val i = if (!pm.isIgnoringBatteryOptimizations(packageName))
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        open(i)
    }

    // ---- pairing -----------------------------------------------------------
    private fun scan() {
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, opts).startScan()
            .addOnSuccessListener { pair(it.rawValue.orEmpty()) }
            .addOnFailureListener { ui.message = "Scan cancelled or unavailable." }
    }

    private fun pair(raw: String) {
        val uri = Uri.parse(raw)
        // Check this first: getQueryParameter() throws for codes such as "WIFI:…" or "tel:…".
        if (uri.isOpaque || uri.scheme != "clipsync" || uri.host != "pair") { ui.message = "That is not a ClipSync pairing code."; return }
        val u = uri.getQueryParameter("u"); val k = uri.getQueryParameter("k"); val t = uri.getQueryParameter("t"); val r = uri.getQueryParameter("r")
        if (u == null || k == null || t == null || r == null) {
            ui.message = "That is not a ClipSync pairing code."; return
        }
        ui.pairing = true; ui.message = null
        lifecycleScope.launch(Dispatchers.IO) {
            val msg = try {
                val device = Crypto.randomHex(16)
                val token = Crypto.randomB64u(32)
                val mac = Relay(r, u).pairComplete(t, device, Relay.sha256Hex(token))
                if (mac == null) "The relay refused this code. It may have expired; make a new one on the Mac."
                else {
                    Crypto.installKeys(Crypto.unb64u(k))
                    val db = Db.of(applicationContext)
                    val keepAuto = Cfg(db).auto
                    db.wipe()
                    Cfg(db).apply { relay = r; user = u; this.device = device; this.token = token; auto = keepAuto }
                    null
                }
            } catch (e: java.io.IOException) { "Could not reach the relay. Check your connection and try again."
            } catch (e: Exception) { "Pairing failed (${e.javaClass.simpleName}). Make a new code on the Mac and try again." }
            if (msg == null && Cfg.of(applicationContext).auto) ClipWatchService.reconnect(applicationContext)
            withContext(Dispatchers.Main) { ui.pairing = false; ui.message = msg; refresh() }
        }
    }

    private fun unpair() {
        ui.message = null
        io {
            Cfg.of(applicationContext).auto = false
            ClipWatchService.stop(applicationContext)
            Db.of(applicationContext).wipe()   // first, so that nothing tries to use keys that are gone
            Crypto.clearKeys()
            refresh()
        }
    }

    private companion object {
        const val MISMATCH = "Clips from the Mac cannot be read because the two keys do not match. Choose Pair phone… on the Mac and scan the new code."
        const val REVOKED = "The relay no longer accepts this phone. Pair it again with a new code from the Mac."
    }
}
