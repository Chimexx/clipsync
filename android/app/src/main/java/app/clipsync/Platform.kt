package app.clipsync

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // Exported receiver: ignore anything but the two system broadcasts.
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        try {
            val auto = Cfg.of(ctx).auto
            android.util.Log.i("ClipSync", "boot/update broadcast ${intent.action}; auto=$auto")
            if (auto) ClipWatchService.start(ctx)
            Watchdog.schedule(ctx)
        } catch (e: Exception) { android.util.Log.w("ClipSync", "boot: $e") }
    }
}

/** Every 15 minutes: restart the watcher if auto mode is on and it died. Needs the battery-optimization exemption. */
class Watchdog(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        // Safety net: anything the watcher queued but could not send before Android stopped it.
        try {
            ClipRepo.flush(c)
            if (Cfg.of(c).auto) ClipWatchService.start(c)
        } catch (e: Exception) { android.util.Log.w("ClipSync", "watchdog: $e") }
        return Result.success()
    }

    companion object {
        fun schedule(ctx: Context) {
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                "watchdog", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<Watchdog>(15, TimeUnit.MINUTES).build(),
            )
        }
    }
}

/** One-tap sync: opens a transparent activity that reads the clip while focused, sends it and collects Mac clips. */
@SuppressLint("StartActivityAndCollapseDeprecated")
class SyncTileService : TileService() {
    override fun onStartListening() {
        val tile = qsTile ?: return
        val cfg = Cfg.of(this)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_clip)
        tile.label = getString(R.string.tile_label)
        tile.state = if (cfg.paired) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                !cfg.paired -> "Not paired"
                ClipWatchService.isAlive(this) -> "Auto on"
                else -> "Tap to sync"
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        val intent = Intent(this, GrabActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated") startActivityAndCollapse(intent) // only below Android 14
        }
    }
}
