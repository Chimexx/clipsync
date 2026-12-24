package app.clipsync.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.clipsync.Db
import dev.chrisbanes.haze.rememberHazeState

enum class Tab(val label: String) { Home("Clips"), Setup("Setup"), Settings("Settings") }

/** Everything the screens show; refreshed by MainActivity. */
class UiState {
    var paired by mutableStateOf(false)
    var autoOn by mutableStateOf(false)
    var watcherAlive by mutableStateOf(false)
    var logOk by mutableStateOf(true)
    var access by mutableStateOf(false)
    var accessRuns by mutableStateOf(false)
    var crash by mutableStateOf("")
    var activity by mutableStateOf("")
    /** Auto mode can notice copies, one way or the other. */
    val detects get() = accessRuns || logOk
    var history by mutableStateOf(emptyList<Db.Hist>())
    var readLogs by mutableStateOf(false)
    var overlay by mutableStateOf(false)
    var battery by mutableStateOf(false)
    var pairing by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    var relayDraft by mutableStateOf("")
}

class Actions(
    val syncNow: () -> Unit,
    val scanQr: () -> Unit,
    val setAuto: (Boolean) -> Unit,
    val unpair: () -> Unit,
    val batterySettings: () -> Unit,
    val overlaySettings: () -> Unit,
    val accessSettings: () -> Unit,
    val appInfo: () -> Unit,
    val fixLogs: () -> Unit,
    val pkg: String,
)

@Composable
fun App(s: UiState, a: Actions) {
    val p = rememberPalette()
    val haze = rememberHazeState()
    var tab by remember { mutableStateOf(Tab.Home) }
    Box(Modifier.fillMaxSize()) {
        GlassBackground(haze, p)
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Text(
                "ClipSync", style = T.title.copy(color = p.text),
                modifier = Modifier.padding(start = 24.dp, top = 20.dp, end = 24.dp, bottom = 10.dp),
            )
            Box(Modifier.weight(1f)) {
                AnimatedContent(
                    tab, label = "tab",
                    transitionSpec = { fadeIn(spring(Spring.DampingRatioLowBouncy)) togetherWith fadeOut() },
                ) { t ->
                    when (t) {
                        Tab.Home -> HomeScreen(s, a, p, haze)
                        Tab.Setup -> SetupScreen(s, a, p, haze)
                        Tab.Settings -> SettingsScreen(s, a, p, haze)
                    }
                }
            }
            TabBar(tab, p, haze) { tab = it }
        }
    }
}

@Composable
private fun TabBar(sel: Tab, p: Palette, haze: dev.chrisbanes.haze.HazeState, onSel: (Tab) -> Unit) {
    val hf = LocalHapticFeedback.current
    Row(
        Modifier.navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp).fillMaxWidth()
            .glass(haze, p, RoundedCornerShape(30.dp)).padding(6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        Tab.entries.forEach { t ->
            val on = t == sel
            val sc by androidx.compose.animation.core.animateFloatAsState(if (on) 1f else 0.96f, spring(Spring.DampingRatioMediumBouncy), label = "sc")
            Box(
                Modifier.weight(1f).scale(sc).clip(RoundedCornerShape(24.dp))
                    .background(if (on) p.accent.copy(alpha = 0.28f) else Color.Transparent)
                    .clickable { hf.performHapticFeedback(HapticFeedbackType.TextHandleMove); onSel(t) }
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center,
            ) { Text(t.label, style = T.h.copy(color = if (on) p.text else p.sub, fontSize = 15.sp)) }
        }
    }
}


@Composable
private fun Pill(text: String, color: Color, p: Palette) {
    Row(
        Modifier.clip(CircleShape).background(p.row).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.size(8.dp))
        Text(text, style = T.small.copy(color = p.text))
    }
}

@Composable
private fun Button(label: String, p: Palette, primary: Boolean = true, onClick: () -> Unit) {
    val hf = LocalHapticFeedback.current
    Box(
        Modifier.clip(RoundedCornerShape(16.dp))
            .background(if (primary) p.accent else p.row)
            .clickable { hf.performHapticFeedback(HapticFeedbackType.LongPress); onClick() }
            .padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, style = T.h.copy(color = if (primary) Color.White else p.text, fontSize = 15.sp)) }
}

@Composable
private fun HomeScreen(s: UiState, a: Actions, p: Palette, haze: dev.chrisbanes.haze.HazeState) {
    LazyColumn(
        Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "status") {
            Column(Modifier.fillMaxWidth().glass(haze, p).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill(if (s.paired) "Paired" else "Not paired", if (s.paired) p.good else p.warn, p)
                    Pill(
                        when {
                            !s.autoOn -> "Auto off"
                            !s.watcherAlive -> "Auto starting…"
                            !s.detects -> if (s.access) "Detection stopped" else "Needs setup"
                            else -> "Auto on"
                        },
                        if (s.autoOn && s.watcherAlive && s.detects) p.good else if (s.autoOn && s.watcherAlive) p.warn else p.sub, p,
                    )
                }
                if (!s.paired) {
                    Text("Scan the QR code shown by the Mac app to pair.", style = T.body.copy(color = p.sub))
                    Button(if (s.pairing) "Pairing…" else "Scan QR code", p) { if (!s.pairing) a.scanQr() }
                } else {
                    Text("Copies go to the Mac on their own in auto mode, or when you tap the Quick Settings tile, or choose Send to Mac for selected text. Clips from the Mac arrive on their own in auto mode too.", style = T.body.copy(color = p.sub))
                    Button("Sync now", p) { a.syncNow() }
                }
                if (s.autoOn && !s.detects && s.access) {
                    Text("“ClipSync copy detection” is on, but Android has stopped it. Turn it off and on again.", style = T.body.copy(color = p.warn))
                    Button("Open settings", p) { a.accessSettings() }
                } else if (s.autoOn && !s.detects) {
                    Text("One switch is missing: ClipSync cannot notice your copies yet. Turn on “ClipSync copy detection” under Installed apps.", style = T.body.copy(color = p.warn))
                    Button("Turn on", p) { a.accessSettings() }
                    Text("If it is greyed out or says “Restricted setting”: tap App info, then ⋮ at the top right, then Allow restricted settings, and try again.", style = T.small.copy(color = p.sub))
                    Button("App info", p, primary = false) { a.appInfo() }
                }
                s.message?.let { Text(it, style = T.small.copy(color = p.warn)) }
            }
        }
        if (s.history.isEmpty()) {
            item(key = "empty") { Text("No clips yet.", style = T.body.copy(color = p.sub), modifier = Modifier.padding(8.dp)) }
        }
        items(s.history, key = { it.id }) { h ->
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(p.row).padding(16.dp)) {
                Text(if (h.dir == "out") "Phone → Mac" else "Mac → Phone", style = T.small.copy(color = if (h.dir == "out") p.accent else p.good))
                Spacer(Modifier.height(4.dp))
                Text(h.text, style = T.body.copy(color = p.text), maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
        item(key = "pad") { Spacer(Modifier.height(8.dp)) }
    }
}

@Composable
private fun Check(ok: Boolean, label: String, p: Palette) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(if (ok) p.good else p.warn))
        Spacer(Modifier.size(10.dp))
        Text(label, style = T.body.copy(color = p.text))
    }
}

@Composable
private fun Command(cmd: String, p: Palette) {
    val ctx = LocalContext.current
    val hf = LocalHapticFeedback.current
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.row).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(cmd, style = T.mono.copy(color = p.text), modifier = Modifier.weight(1f))
        Spacer(Modifier.size(8.dp))
        Text(
            "Copy", style = T.small.copy(color = p.accent, fontWeight = FontWeight.SemiBold),
            modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable {
                hf.performHapticFeedback(HapticFeedbackType.LongPress)
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("adb", cmd))
            }.padding(8.dp),
        )
    }
}

@Composable
private fun SetupScreen(s: UiState, a: Actions, p: Palette, haze: dev.chrisbanes.haze.HazeState) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(Modifier.fillMaxWidth().glass(haze, p).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Copy detection", style = T.h.copy(color = p.text))
                Text("Turn on “ClipSync copy detection” under Accessibility, Installed apps. It notices the “Copied” message and taps on “Copy”; it cannot read your screen. No computer needed, and it stays on after a restart.", style = T.body.copy(color = p.sub))
                Check(s.accessRuns, if (s.access && !s.accessRuns) "Copy detection on, but stopped by Android" else "Copy detection on", p)
                Check(s.battery, "Battery optimization off", p)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button("Accessibility", p) { a.accessSettings() }
                    Button("App info", p, primary = false) { a.appInfo() }
                }
                Text("Greyed out or “Restricted setting”? In App info tap ⋮ at the top right, then Allow restricted settings.", style = T.small.copy(color = p.sub))
            }
        }
        if (s.activity.isNotBlank() || s.crash.isNotBlank()) item {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(p.row).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Recent activity", style = T.h.copy(color = p.text))
                if (s.activity.isNotBlank()) Text(s.activity, style = T.small.copy(color = p.sub))
                if (s.crash.isNotBlank()) Text("Last crash: ${s.crash}", style = T.small.copy(color = p.warn))
            }
        }
        item {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(p.row).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Keep it alive", style = T.h.copy(color = p.text))
                Text("Let the app skip battery optimization, and on some phones allow autostart, so Android does not stop the watcher.", style = T.body.copy(color = p.sub))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button("Battery", p) { a.batterySettings() }
                    Button("Overlay", p, primary = false) { a.overlaySettings() }
                }
            }
        }
        if (!s.access) item {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(p.row).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Alternative: log access", style = T.h.copy(color = p.text))
                Text("Only if you do not want to use Accessibility. Run both from a computer with USB debugging, then force-stop and reopen this app. Android asks again after every restart.", style = T.body.copy(color = p.sub))
                Command("adb shell pm grant ${a.pkg} android.permission.READ_LOGS", p)
                Command("adb shell appops set ${a.pkg} SYSTEM_ALERT_WINDOW allow", p)
                Check(s.readLogs, "Log access (READ_LOGS)", p)
                Check(s.overlay, "Draw over other apps", p)
                Check(s.logOk, "Log access approved", p)
                if (s.autoOn && s.readLogs && !s.logOk) Button("Ask for log access", p, primary = false) { a.fixLogs() }
            }
        }
    }
}

@Composable
private fun SettingsScreen(s: UiState, a: Actions, p: Palette, haze: dev.chrisbanes.haze.HazeState) {
    val hf = LocalHapticFeedback.current
    var confirm by remember { mutableIntStateOf(0) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(Modifier.fillMaxWidth().glass(haze, p).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto mode", style = T.h.copy(color = p.text))
                        Text("Send every copy to the Mac. Needs copy detection, see Setup.", style = T.small.copy(color = p.sub))
                    }
                    Switch(
                        s.autoOn, { hf.performHapticFeedback(HapticFeedbackType.LongPress); a.setAuto(it) },
                        colors = SwitchDefaults.colors(checkedTrackColor = p.accent),
                    )
                }
                Text("Quick Settings tile", style = T.h.copy(color = p.text))
                Text("Swipe down twice, tap the pencil, and drag “Clip sync” into your tiles. One tap sends the clipboard and fetches clips from the Mac.", style = T.body.copy(color = p.sub))
            }
        }
        item {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(p.row).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Pairing", style = T.h.copy(color = p.text))
                Text(if (s.paired) "Paired with your Mac. Unpairing deletes the keys and clip history from this phone; pair again with a new QR code." else "Not paired. Scan the QR code from the Mac app on the Clips tab.", style = T.small.copy(color = p.sub))
                if (s.paired) {
                    Button(if (confirm == 0) "Unpair this phone" else "Tap again to confirm", p, primary = false) {
                        if (confirm == 0) confirm = 1 else { confirm = 0; a.unpair() }
                    }
                }
            }
        }
    }
}
