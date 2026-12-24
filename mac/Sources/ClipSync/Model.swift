import AppKit
import Combine
import CoreImage
import Foundation
import Network
import ServiceManagement
import ClipSyncCore

/// Pasteboard marker: clips we write carry it so our own watcher (and history apps that care) can tell them apart.
/// It is a plain custom type, NOT org.nspasteboard.TransientType/ConcealedType, so history apps still record the clip.
let markerType = NSPasteboard.PasteboardType("com.clipsync.remote")
/// Passwords, and text that is only on the pasteboard for a moment.
private let privateTypes: Set<NSPasteboard.PasteboardType> = [
    .init("org.nspasteboard.ConcealedType"), .init("org.nspasteboard.TransientType"),
]

@MainActor
final class Model: ObservableObject {
    @Published var connected = false
    @Published var recent: [String] = []
    @Published var qr: NSImage?
    @Published var pairError: String?
    @Published var paired = false
    @Published var pairDone = false
    @Published var autoSend: Bool { didSet { UserDefaults.standard.set(autoSend, forKey: "autoSend"); updateWatcher() } }
    @Published var launchAtLogin: Bool = SMAppService.mainApp.status == .enabled

    private var state: PairState?
    private var task: URLSessionWebSocketTask?
    private var reconnectDelay: Double = 1
    private var pingTimer: Timer?
    private var pasteTimer: Timer?
    private var lastChange = NSPasteboard.general.changeCount
    private var lastRecvFp: String?
    private var lastRecvAt = Date.distantPast
    private var lastSentFp: String?
    private var lastSentAt = Date.distantPast
    private var generation = 0
    private var handledIds: [String] = []       // newest last; see handle()
    private let pathMonitor = NWPathMonitor()
    private var lastPath: String?
    /// Without this, App Nap slows down a menu bar app's timers and network after a while.
    private let activity = ProcessInfo.processInfo.beginActivity(options: .userInitiatedAllowingIdleSystemSleep, reason: "Clipboard sync")

    private struct Outgoing { let id: String; let ts: Int64; let fp: String; let blob: String; let created: Date }
    private var outbox: [Outgoing] = []         // waits here while offline
    private var flushing = false

    init() {
        autoSend = UserDefaults.standard.bool(forKey: "autoSend")   // off by default
        state = Keychain.load()
        paired = state != nil
        NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in self?.reconnect(immediately: true) }
        }
        // After a network change the old connection is dead, but would only be noticed much later.
        pathMonitor.pathUpdateHandler = { [weak self] path in
            let name = path.status == .satisfied ? path.availableInterfaces.map(\.name).joined(separator: ",") : nil
            Task { @MainActor in
                guard let self, name != self.lastPath else { return }
                self.lastPath = name
                if name != nil { self.reconnect(immediately: true) }
            }
        }
        connect()
        updateWatcher()
        pathMonitor.start(queue: .main)
    }

    var relayURL: String? { state?.relay ?? UserDefaults.standard.string(forKey: "relay") }
    var statusText: String {
        if !paired { return relayURL == nil ? "Set the relay address first" : "Not paired" }
        return connected ? "Connected" : "Connecting…"
    }

    // MARK: settings
    func setRelay(_ s: String) {
        var u = s.trimmingCharacters(in: .whitespacesAndNewlines)
        while u.hasSuffix("/") { u.removeLast() }
        guard let url = URL(string: u), url.scheme == "https" || url.scheme == "http", url.host != nil else { pairError = "That is not a valid address."; return }
        if state != nil && state?.relay != u { unpair() }
        UserDefaults.standard.set(u, forKey: "relay")
        pairError = nil
    }

    func setLaunchAtLogin(_ on: Bool) {
        do { if on { try SMAppService.mainApp.register() } else { try SMAppService.mainApp.unregister() } } catch { pairError = "Launch at login: \(error.localizedDescription)" }
        launchAtLogin = SMAppService.mainApp.status == .enabled
    }

    func unpair() {
        Keychain.delete(); state = nil; paired = false; qr = nil; outbox = []; disconnect()
    }

    // MARK: pairing
    func startPairing() async {
        pairError = nil; qr = nil; pairDone = false
        guard let relay = relayURL else { pairError = "Set the relay address first."; return }
        let master = ClipCrypto.randomData(32)
        let keys = ClipCrypto.derive(master: master)
        let pairToken = ClipCrypto.randomHex(16)
        var st = state ?? PairState(
            relay: relay, user: ClipCrypto.randomHex(16), device: ClipCrypto.randomHex(16),
            token: ClipCrypto.b64u(ClipCrypto.randomData(32)), encKey: "", fpKey: "")
        let pairHash = ClipCrypto.sha256Hex(pairToken)
        if state == nil {
            st.encKey = ClipCrypto.b64u(keys.encData); st.fpKey = ClipCrypto.b64u(keys.fpData)
        } else {
            st.pending = PairState.Pending(encKey: ClipCrypto.b64u(keys.encData), fpKey: ClipCrypto.b64u(keys.fpData), pairHash: pairHash)
        }
        do {
            let body: [String: Any] = ["device": st.device, "tokenHash": ClipCrypto.sha256Hex(st.token), "pairTokenHash": pairHash]
            let (code, _) = try await http(st, "POST", "/v1/pair/start", body: body, authed: state != nil)
            guard code == 200 else { pairError = "The relay refused pairing (\(code))."; return }
        } catch { pairError = "Could not reach the relay."; return }
        guard Keychain.save(st) else { pairError = "Could not save keys to the Keychain."; return }
        state = st; paired = true
        var c = URLComponents(); c.scheme = "clipsync"; c.host = "pair"
        c.queryItems = [
            .init(name: "u", value: st.user), .init(name: "m", value: st.device), .init(name: "k", value: ClipCrypto.b64u(master)),
            .init(name: "t", value: pairToken), .init(name: "r", value: st.relay),
        ]
        let code = Self.qrImage(c.string ?? "")
        qr = code
        reconnect(immediately: true)
        // Hide the code after two minutes; the relay stops accepting the token then anyway.
        Task { try? await Task.sleep(nanoseconds: 120_000_000_000); if self.qr === code { self.qr = nil } }   // not a newer code
    }

    static func qrImage(_ s: String) -> NSImage? {
        guard let f = CIFilter(name: "CIQRCodeGenerator") else { return nil }
        f.setValue(Data(s.utf8), forKey: "inputMessage"); f.setValue("M", forKey: "inputCorrectionLevel")
        guard let out = f.outputImage?.transformed(by: CGAffineTransform(scaleX: 8, y: 8)) else { return nil }
        let rep = NSCIImageRep(ciImage: out)
        let img = NSImage(size: rep.size); img.addRepresentation(rep); return img
    }

    // MARK: HTTP
    private func http(_ st: PairState, _ method: String, _ path: String, body: [String: Any]? = nil, authed: Bool = true) async throws -> (Int, [String: Any]?) {
        var req = URLRequest(url: URL(string: st.relay + path)!)
        req.httpMethod = method; req.timeoutInterval = 15
        req.setValue(st.user, forHTTPHeaderField: "x-user")
        req.setValue("application/json", forHTTPHeaderField: "content-type")
        if authed { req.setValue("Bearer \(st.token)", forHTTPHeaderField: "authorization") }
        if let body { req.httpBody = try JSONSerialization.data(withJSONObject: body) }
        let (data, resp) = try await URLSession.shared.data(for: req)
        return ((resp as? HTTPURLResponse)?.statusCode ?? 0, try? JSONSerialization.jsonObject(with: data) as? [String: Any])
    }

    // MARK: websocket
    private func disconnect() {
        generation += 1
        task?.cancel(with: .goingAway, reason: nil); task = nil
        pingTimer?.invalidate(); pingTimer = nil
        connected = false
    }

    func reconnect(immediately: Bool) {
        disconnect()
        if immediately { reconnectDelay = 1 }
        connect()
    }

    private func connect() {
        guard let st = state, task == nil else { return }
        var comps = URLComponents(string: st.relay + "/v1/connect")!
        comps.scheme = comps.scheme == "http" ? "ws" : "wss"
        var req = URLRequest(url: comps.url!)
        req.setValue(st.user, forHTTPHeaderField: "x-user")
        req.setValue("Bearer \(st.token)", forHTTPHeaderField: "authorization")
        let t = URLSession.shared.webSocketTask(with: req)
        task = t; let gen = generation
        t.resume()
        receive(t, gen)
        // "Connected" must not wait for the first clip: a ping only completes once the handshake has.
        ping(t, gen)
        pingTimer = Timer.scheduledTimer(withTimeInterval: 30, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.ping(t, gen) }
        }
    }

    /// A ping on a dead connection neither fails nor completes, so no answer within 12 s counts as a failure.
    /// Otherwise the menu says "Connected" while clips pile up on the relay.
    private func ping(_ t: URLSessionWebSocketTask, _ gen: Int) {
        guard gen == generation else { return }
        let timeout = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 12_000_000_000)
            guard !Task.isCancelled, let self, gen == self.generation else { return }
            self.scheduleReconnect()
        }
        t.sendPing { [weak self] err in
            Task { @MainActor in
                timeout.cancel()
                guard let self, gen == self.generation else { return }
                if err != nil { self.scheduleReconnect(); return }
                self.connected = true; self.reconnectDelay = 1
                self.flushOutbox()
            }
        }
    }

    private func receive(_ t: URLSessionWebSocketTask, _ gen: Int) {
        t.receive { [weak self] result in
            Task { @MainActor in
                guard let self, gen == self.generation else { return }
                switch result {
                case .failure: self.scheduleReconnect()
                case .success(let msg):
                    self.connected = true; self.reconnectDelay = 1
                    if case .string(let s) = msg { self.handle(s) }
                    self.receive(t, gen)
                }
            }
        }
    }

    private func scheduleReconnect() {
        disconnect()
        let d = reconnectDelay; reconnectDelay = min(reconnectDelay * 2, 60)
        Task { try? await Task.sleep(nanoseconds: UInt64(d * 1_000_000_000)); if self.task == nil { self.connect() } }
    }

    private func handle(_ s: String) {
        guard let j = try? JSONSerialization.jsonObject(with: Data(s.utf8)) as? [String: Any], let type = j["type"] as? String else { return }
        if type == "paired" {
            if let p = state?.pending, j["pair"] as? String == p.pairHash { finishPairing() }
            return
        }
        guard type == "clip",
              let id = j["id"] as? String, let from = j["from"] as? String, let blob = j["blob"] as? String,
              let ts = (j["ts"] as? NSNumber)?.int64Value, let keys = state?.keys else { return }
        // Seen before means our acknowledgement got lost. Do not put old text back on the pasteboard.
        if !handledIds.contains(id) {
            if let text = try? ClipCrypto.open(blob, keys: keys, id: id, from: from, ts: ts) {
                writePasteboard(text, keys: keys)
                remember(text)
            } else if let next = state?.pendingKeys, let text = try? ClipCrypto.open(blob, keys: next, id: id, from: from, ts: ts) {
                finishPairing()   // the phone already uses the new keys
                writePasteboard(text, keys: next)
                remember(text)
            } else {
                pairError = "A clip from the phone could not be read. Pair the phone again."
            }
            handledIds.append(id)
            if handledIds.count > 500 { handledIds.removeFirst(handledIds.count - 500) }
        }
        // Acknowledge whether or not it decrypted, so a bad clip cannot pile up on the relay.
        let ack = #"{"type":"ack","ids":["\#(id)"]}"#
        task?.send(.string(ack)) { _ in }
    }

    private func finishPairing() {
        guard var st = state else { return }
        st.promotePending()
        state = st
        if !Keychain.save(st) { pairError = "Could not save keys to the Keychain." }
        outbox = []   // encrypted for the phone that was just replaced
        qr = nil
        pairDone = true
    }

    private func remember(_ text: String) {
        recent.insert(text, at: 0)
        if recent.count > 5 { recent.removeLast(recent.count - 5) }
    }

    // MARK: pasteboard
    private func writePasteboard(_ text: String, keys: ClipCrypto.Keys) {
        lastRecvFp = ClipCrypto.fingerprint(text, keys: keys); lastRecvAt = Date()
        lastSentAt = .distantPast            // the clipboards changed, so copying our last clip again is not a duplicate
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.declareTypes([.string, markerType], owner: nil)
        pb.setString(text, forType: .string)
        pb.setData(Data([1]), forType: markerType)
        lastChange = pb.changeCount          // so our own watcher does not treat this write as a user copy
    }

    private func updateWatcher() {
        pasteTimer?.invalidate(); pasteTimer = nil
        guard autoSend else { return }
        lastChange = NSPasteboard.general.changeCount
        pasteTimer = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in
            Task { @MainActor in self?.pollPasteboard() }
        }
    }

    private func pollPasteboard() {
        let pb = NSPasteboard.general
        guard pb.changeCount != lastChange else { return }
        lastChange = pb.changeCount
        let types = pb.types ?? []
        if types.contains(markerType) || !privateTypes.isDisjoint(with: types) { return }   // ours, or a password manager's
        sendText(pb.string(forType: .string))
    }

    func sendClipboardNow() { sendText(NSPasteboard.general.string(forType: .string), force: true) }

    private func sendText(_ text: String?, force: Bool = false) {
        guard let text, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              text.utf8.count <= 65_536, let st = state, let keys = st.keys else { return }
        let fp = ClipCrypto.fingerprint(text, keys: keys)
        let now = Date()
        if !force, fp == lastRecvFp, now.timeIntervalSince(lastRecvAt) < 5 { return }                      // echo
        if !force, fp == lastSentFp, now.timeIntervalSince(lastSentAt) < 10 { return }
        lastSentFp = fp; lastSentAt = now
        lastRecvAt = .distantPast            // the phone will hold this text now, so re-copying the received one is not an echo
        let id = UUID().uuidString.lowercased()
        let ts = Int64(now.timeIntervalSince1970 * 1000)
        guard let blob = try? ClipCrypto.seal(text, keys: keys, id: id, from: st.device, ts: ts) else { return }
        remember("→ " + text)
        outbox.append(Outgoing(id: id, ts: ts, fp: fp, blob: blob, created: now))
        if outbox.count > 100 { outbox.removeFirst(outbox.count - 100) }
        flushOutbox()
    }

    /// Uploads in order. Clips stay queued while offline; every successful ping tries again.
    /// The relay ignores a repeated id, so a retry cannot create duplicates.
    private func flushOutbox() {
        guard !flushing, !outbox.isEmpty else { return }
        flushing = true
        Task {
            defer { flushing = false }
            outbox.removeAll { Date().timeIntervalSince($0.created) > 3 * 24 * 3600 }
            while let c = outbox.first, let st = state {
                let code = (try? await http(st, "POST", "/v1/clips", body: ["id": c.id, "ts": c.ts, "fp": c.fp, "blob": c.blob]))?.0 ?? 0
                switch code {
                case 200..<300:
                    if pairError == Self.sendFailed { pairError = nil }
                case 400, 409, 413:          // 409: no phone paired yet. Retrying would not help.
                    pairError = code == 409 ? "No phone is paired yet." : "The relay refused a clip (\(code))."
                default:
                    pairError = Self.sendFailed
                    return
                }
                outbox.removeAll { $0.id == c.id }
            }
        }
    }
    private static let sendFailed = "Offline. Clips will be sent when the connection is back."
}
