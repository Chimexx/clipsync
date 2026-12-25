import Foundation
import Security
import ClipSyncCore

/// Everything the Mac needs to talk to the relay, kept in one Keychain item:
/// this device only, available after first unlock, never synced to iCloud.
struct PairState: Codable {
    var relay: String
    var user: String
    var device: String
    var token: String
    var encKey: String   // base64url
    var fpKey: String    // base64url

    /// Keys from a pairing code that no phone has scanned yet. The current keys stay in use until one does,
    /// so opening "Pair phone…" and closing it again does not break the phone that is already paired.
    struct Pending: Codable {
        var encKey: String
        var fpKey: String
        var pairHash: String   // SHA-256 of the pairing token; the relay names it when the phone has paired
    }
    var pending: Pending?

    var keys: ClipCrypto.Keys? { Self.keys(encKey, fpKey) }
    var pendingKeys: ClipCrypto.Keys? { pending.flatMap { Self.keys($0.encKey, $0.fpKey) } }

    private static func keys(_ enc: String, _ fp: String) -> ClipCrypto.Keys? {
        guard let e = ClipCrypto.unb64u(enc), let f = ClipCrypto.unb64u(fp) else { return nil }
        return ClipCrypto.Keys(encData: e, fpData: f)
    }

    /// The phone has scanned the code: switch to its keys.
    mutating func promotePending() {
        guard let p = pending else { return }
        encKey = p.encKey; fpKey = p.fpKey; pending = nil
    }
}

enum Keychain {
    private static let service = "app.clipsync.mac"
    private static let account = "pair-state"

    private static var base: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: account]
    }

    static func load() -> PairState? {
        var q = base
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let data = out as? Data else { return nil }
        return try? JSONDecoder().decode(PairState.self, from: data)
    }

    @discardableResult
    static func save(_ s: PairState) -> Bool {
        guard let data = try? JSONEncoder().encode(s) else { return false }
        SecItemDelete(base as CFDictionary)
        var q = base
        q[kSecValueData as String] = data
        q[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(q as CFDictionary, nil) == errSecSuccess
    }

    static func delete() { SecItemDelete(base as CFDictionary) }
}
