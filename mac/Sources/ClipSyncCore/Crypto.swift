import CryptoKit
import Foundation

/// AES-256-GCM clip encryption. See protocol/PROTOCOL.md.
public enum ClipCrypto {
    public static let version: UInt8 = 1

    public struct Keys {
        public let enc: SymmetricKey
        public let fp: SymmetricKey
        public init(enc: SymmetricKey, fp: SymmetricKey) { self.enc = enc; self.fp = fp }
        public init(encData: Data, fpData: Data) { self.init(enc: SymmetricKey(data: encData), fp: SymmetricKey(data: fpData)) }
        public var encData: Data { enc.withUnsafeBytes { Data($0) } }
        public var fpData: Data { fp.withUnsafeBytes { Data($0) } }
    }

    /// HKDF-SHA256 with salt "clipsync-v1" and info "enc" / "fp".
    public static func derive(master: Data) -> Keys {
        let ikm = SymmetricKey(data: master)
        let salt = Data("clipsync-v1".utf8)
        func key(_ info: String) -> SymmetricKey {
            HKDF<SHA256>.deriveKey(inputKeyMaterial: ikm, salt: salt, info: Data(info.utf8), outputByteCount: 32)
        }
        return Keys(enc: key("enc"), fp: key("fp"))
    }

    public static func aad(id: String, from: String, ts: Int64) -> Data {
        Data("clipsync1|\(id)|\(from)|\(ts)".utf8)
    }

    /// `nonce` is nil in production (random); tests pass a fixed 12-byte nonce.
    public static func seal(_ text: String, keys: Keys, id: String, from: String, ts: Int64, nonce: Data? = nil) throws -> String {
        let n = try nonce.map { try AES.GCM.Nonce(data: $0) } ?? AES.GCM.Nonce()
        let box = try AES.GCM.seal(Data(text.utf8), using: keys.enc, nonce: n, authenticating: aad(id: id, from: from, ts: ts))
        guard let combined = box.combined else { throw CryptoError.badBlob }
        return b64u(Data([version]) + combined)   // version | nonce(12) | ciphertext | tag(16)
    }

    public static func open(_ blob: String, keys: Keys, id: String, from: String, ts: Int64) throws -> String {
        guard let raw = unb64u(blob), raw.count >= 1 + 12 + 16, raw[raw.startIndex] == version else { throw CryptoError.badBlob }
        let box = try AES.GCM.SealedBox(combined: raw.dropFirst())
        let plain = try AES.GCM.open(box, using: keys.enc, authenticating: aad(id: id, from: from, ts: ts))
        guard let s = String(data: plain, encoding: .utf8) else { throw CryptoError.badBlob }
        return s
    }

    /// First 16 bytes of HMAC-SHA256(fpKey, utf8 text), hex.
    public static func fingerprint(_ text: String, keys: Keys) -> String {
        let mac = HMAC<SHA256>.authenticationCode(for: Data(text.utf8), using: keys.fp)
        return hex(Data(mac).prefix(16))
    }

    public enum CryptoError: Error { case badBlob }

    // ---- encoding helpers ----
    public static func hex(_ d: Data) -> String { d.map { String(format: "%02x", $0) }.joined() }

    public static func unhex(_ s: String) -> Data? {
        guard s.count % 2 == 0 else { return nil }
        var out = Data(); var i = s.startIndex
        while i < s.endIndex {
            let j = s.index(i, offsetBy: 2)
            guard let b = UInt8(s[i..<j], radix: 16) else { return nil }
            out.append(b); i = j
        }
        return out
    }

    public static func b64u(_ d: Data) -> String {
        d.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    public static func unb64u(_ s: String) -> Data? {
        var t = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while t.count % 4 != 0 { t += "=" }
        return Data(base64Encoded: t)
    }

    public static func randomData(_ n: Int) -> Data {
        var g = SystemRandomNumberGenerator()
        return Data((0..<n).map { _ in UInt8.random(in: 0...255, using: &g) })
    }

    public static func randomHex(_ n: Int) -> String { hex(randomData(n)) }

    public static func sha256Hex(_ s: String) -> String { hex(Data(SHA256.hash(data: Data(s.utf8)))) }
}
