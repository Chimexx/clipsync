import AppKit
import SwiftUI

@main
struct ClipSyncApp: App {
    @StateObject private var model = Model()

    var body: some Scene {
        MenuBarExtra("ClipSync", systemImage: model.connected ? "doc.on.clipboard.fill" : "doc.on.clipboard") {
            MenuContent().environmentObject(model)
        }
        Window("Pair phone", id: "pair") {
            PairView().environmentObject(model)
        }
        .windowResizability(.contentSize)
    }
}

struct MenuContent: View {
    @EnvironmentObject var model: Model
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        Text(model.statusText)
        if let e = model.pairError { Text(e) }
        Divider()
        if model.recent.isEmpty {
            Text("No clips yet")
        } else {
            ForEach(Array(model.recent.enumerated()), id: \.offset) { _, clip in
                Text(String(clip.replacingOccurrences(of: "\n", with: " ").prefix(48)))
            }
        }
        Divider()
        Button("Pair phone…") {
            NSApp.activate(ignoringOtherApps: true)
            openWindow(id: "pair")
            Task { await model.startPairing() }
        }
        Button("Send clipboard to phone") { model.sendClipboardNow() }.disabled(!model.paired)
        Toggle("Send Mac copies automatically", isOn: $model.autoSend).disabled(!model.paired)
        Toggle("Launch at login", isOn: Binding(get: { model.launchAtLogin }, set: { model.setLaunchAtLogin($0) }))
        Divider()
        Button("Relay address…") { askRelay() }
        if model.paired { Button("Unpair") { model.unpair() } }
        Divider()
        Button("Quit ClipSync") { NSApplication.shared.terminate(nil) }.keyboardShortcut("q")
    }

    private func askRelay() {
        NSApp.activate(ignoringOtherApps: true)
        let alert = NSAlert()
        alert.messageText = "Relay address"
        alert.informativeText = "The https address of your deployed relay, for example https://clipsync-relay.yourname.workers.dev. Changing it unpairs this Mac."
        let field = NSTextField(frame: NSRect(x: 0, y: 0, width: 360, height: 24))
        field.stringValue = model.relayURL ?? ""
        alert.accessoryView = field
        alert.addButton(withTitle: "Save"); alert.addButton(withTitle: "Cancel")
        if alert.runModal() == .alertFirstButtonReturn { model.setRelay(field.stringValue) }
    }
}

struct PairView: View {
    @EnvironmentObject var model: Model

    var body: some View {
        VStack(spacing: 14) {
            if let qr = model.qr {
                Image(nsImage: qr).interpolation(.none).resizable().frame(width: 260, height: 260)
                Text("On your phone: ClipSync → Scan QR code.\nThe code works for two minutes.").multilineTextAlignment(.center).font(.callout)
            } else if let e = model.pairError {
                Text(e).foregroundStyle(.red)
            } else {
                ProgressView()
                Text("Making a pairing code…")
            }
            Button("Make a new code") { Task { await model.startPairing() } }
        }
        .padding(24).frame(width: 340)
    }
}
