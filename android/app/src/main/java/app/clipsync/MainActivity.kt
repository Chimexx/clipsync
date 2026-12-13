package app.clipsync

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import app.clipsync.ui.Actions
import app.clipsync.ui.App
import app.clipsync.ui.UiState
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.Dispatchers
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
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    },
                    fixLogs = { ClipWatchService.restartLogs(this); window.decorView.postDelayed({ refresh() }, 4000) },
                    pkg = packageName,
                ),
            )
        }
    }

    override fun onResume() {
        super.onResume()
        // Auto mode is on: make sure the watcher runs. Starting an already-running service is harmless,
        // and the heartbeat can be stale right after an update or a crash, so do not trust it here.
        if (Cfg.of(this).auto) ClipWatchService.start(this)
        refresh()
        lifecycleScope.launch(Dispatchers.IO) {
            ClipRepo.flush(applicationContext)
            ClipRepo.collect(applicationContext)
            withContext(Dispatchers.Main) { refresh() }
        }
    }

    /** Opening the app counts as a tap: read the clip now that we are focused. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) { focusedOnce = false; return }
        if (focusedOnce) return
        focusedOnce = true
        val text = ClipRepo.readLocal(this) ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            if (ClipRepo.send(applicationContext, text, fromOpen = true)) withContext(Dispatchers.Main) { refresh() }
        }
    }

    private fun refresh() {
        val cfg = Cfg.of(this)
        ui.paired = cfg.paired
        ui.autoOn = cfg.auto
        ui.watcherAlive = ClipWatchService.isAlive(this)
        ui.logOk = cfg.logOk
        ui.readLogs = checkSelfPermission(android.Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED
        ui.overlay = Settings.canDrawOverlays(this)
        ui.battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        lifecycleScope.launch(Dispatchers.IO) {
            val h = Db.of(applicationContext).history()
            withContext(Dispatchers.Main) { ui.history = h }
        }
    }

    private fun sync() {
        ui.message = null
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = ClipRepo.flush(applicationContext)
            val n = ClipRepo.collect(applicationContext)
            withContext(Dispatchers.Main) {
                ui.message = if (!ok) "Offline. Clips will go when the network is back." else if (n > 0) "Got $n clip${if (n == 1) "" else "s"} from the Mac." else null
                refresh()
            }
        }
    }

    private fun setAuto(on: Boolean) {
        Cfg.of(this).auto = on
        if (on) ClipWatchService.start(this) else ClipWatchService.stop(this)
        ui.autoOn = on
        window.decorView.postDelayed({ refresh() }, 1500)
    }

    private fun batterySettings() {
        val pm = getSystemService(PowerManager::class.java)
        val i = if (!pm.isIgnoringBatteryOptimizations(packageName))
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        startActivity(i)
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
        val u = uri.getQueryParameter("u"); val k = uri.getQueryParameter("k"); val t = uri.getQueryParameter("t"); val r = uri.getQueryParameter("r")
        if (uri.scheme != "clipsync" || uri.host != "pair" || u == null || k == null || t == null || r == null) {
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
            withContext(Dispatchers.Main) { ui.pairing = false; ui.message = msg; refresh() }
        }
    }

    private fun unpair() {
        ClipWatchService.stop(this)
        lifecycleScope.launch(Dispatchers.IO) {
            Crypto.clearKeys()
            Db.of(applicationContext).wipe()
            withContext(Dispatchers.Main) { refresh() }
        }
    }
}
