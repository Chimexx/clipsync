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

    /// Menu bar apps have no Edit menu, so Cmd+V/C/X/A do nothing in text fields. Add a minimal one.
    private func ensureEditMenu() {
        let main = NSApp.mainMenu ?? NSMenu()
        if main.items.contains(where: { $0.submenu?.title == "Edit" }) { return }
        let edit = NSMenu(title: "Edit")
        edit.addItem(withTitle: "Cut", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        edit.addItem(withTitle: "Copy", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        edit.addItem(withTitle: "Paste", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        edit.addItem(withTitle: "Select All", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        let item = NSMenuItem(title: "Edit", action: nil, keyEquivalent: "")
        item.submenu = edit
        main.addItem(item)
        NSApp.mainMenu = main
    }

    private func askRelay() {
        NSApp.activate(ignoringOtherApps: true)
        ensureEditMenu()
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
            } else if model.pairDone {
                Text("Phone paired.").font(.headline)
            } else if let e = model.pairError {
                Text(e).foregroundStyle(.red)
            } else {
                ProgressView()
                Text("Making a pairing code…")
            }
            Button("Make a new code") { Task { await model.startPairing() } }
        }
        .padding(24).frame(width: 340)
        .onDisappear { model.qr = nil }   // never leave the pairing code in memory after the window closes
    }
}
