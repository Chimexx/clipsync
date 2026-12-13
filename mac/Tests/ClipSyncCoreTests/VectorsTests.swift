import XCTest
@testable import ClipSyncCore

/// Reads protocol/vectors.json, the same file the Android and relay tests use.
final class VectorsTests: XCTestCase {
    struct Case: Decodable { let text, id, from: String; let ts: Int64; let fp, nonceHex, blob: String }
    struct Vectors: Decodable { let masterHex, encKeyHex, fpKeyHex: String; let cases: [Case] }

    func load() throws -> Vectors {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("protocol/vectors.json")
        return try JSONDecoder().decode(Vectors.self, from: Data(contentsOf: url))
    }

    func testHKDF() throws {
        let v = try load()
        let keys = ClipCrypto.derive(master: ClipCrypto.unhex(v.masterHex)!)
        XCTAssertEqual(ClipCrypto.hex(keys.encData), v.encKeyHex)
        XCTAssertEqual(ClipCrypto.hex(keys.fpData), v.fpKeyHex)
    }

    func testFingerprintsAndBlobs() throws {
        let v = try load()
        let keys = ClipCrypto.derive(master: ClipCrypto.unhex(v.masterHex)!)
        for c in v.cases {
            XCTAssertEqual(ClipCrypto.fingerprint(c.text, keys: keys), c.fp)
            let blob = try ClipCrypto.seal(c.text, keys: keys, id: c.id, from: c.from, ts: c.ts, nonce: ClipCrypto.unhex(c.nonceHex)!)
            XCTAssertEqual(blob, c.blob)
            XCTAssertEqual(try ClipCrypto.open(c.blob, keys: keys, id: c.id, from: c.from, ts: c.ts), c.text)
        }
    }

    func testTamperedAssociatedDataFails() throws {
        let v = try load()
        let keys = ClipCrypto.derive(master: ClipCrypto.unhex(v.masterHex)!)
        let c = v.cases[0]
        XCTAssertThrowsError(try ClipCrypto.open(c.blob, keys: keys, id: "other", from: c.from, ts: c.ts))
    }
}
