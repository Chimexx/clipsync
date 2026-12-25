import Foundation

/// Opens this copy of the app at login, through a LaunchAgent file.
/// Not SMAppService: it checks the app's exact signature, and an ad hoc signature changes with every build,
/// so macOS refuses a new build with "Operation not permitted".
enum LoginItem {
    private static let label = "app.clipsync.mac.login"
    private static var file: URL {
        FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask)[0].appendingPathComponent("LaunchAgents/\(label).plist")
    }

    private struct Agent: Codable, Equatable {
        var Label: String
        var ProgramArguments: [String]
        var RunAtLoad = true          // once per login; no KeepAlive, so Quit really quits
    }
    private static var agent: Agent { Agent(Label: label, ProgramArguments: ["/usr/bin/open", Bundle.main.bundlePath]) }

    struct TemporaryLocation: LocalizedError {
        var errorDescription: String? { "Move ClipSync to Applications and open it from there first." }
    }

    /// False when the file points at another copy of the app; turning it on then switches to this copy.
    static var isEnabled: Bool {
        guard let data = try? Data(contentsOf: file) else { return false }
        return (try? PropertyListDecoder().decode(Agent.self, from: data)) == agent
    }

    static func enable() throws {
        // macOS runs a freshly downloaded app from a random path that is gone after a restart.
        if Bundle.main.bundlePath.contains("/AppTranslocation/") { throw TemporaryLocation() }
        let encoder = PropertyListEncoder()
        encoder.outputFormat = .xml
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try encoder.encode(agent).write(to: file, options: .atomic)
    }

    static func disable() throws {
        guard FileManager.default.fileExists(atPath: file.path) else { return }
        try FileManager.default.removeItem(at: file)
    }
}
