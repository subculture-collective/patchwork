import OSLog
import WebRTC
import XCTest
@testable import PatchworkCore
@testable import PatchworkPeer

/// Real connections of the WebRTC library, both ends in this process. They need no relay, so only a person who
/// asks for these tests runs them: see the README. No failure here says what an address was.
@MainActor
final class WebRtcPeerTests: XCTestCase {
    private let made = #"{"kind":"auth","proof":"made-up-canary"}"#

    /// One end. It passes everything on to the other at once, as the server does.
    @MainActor
    private final class End {
        var peer: WebRtcPeer!
        weak var other: End?
        var opened = false, accepted = false, closed = false, wrong = false
        var heard: [String] = [], early: [PeerCandidate] = []

        init(offers: Bool) {
            // Straight to the other end. The app's own factory cannot make such a connection.
            peer = WebRtcPeer(RTCConfiguration(), offers: offers) { [weak self] in self?.hear($0) }
        }
        private func hear(_ event: PeerEvent) {
            switch event {
            case .described(let description): other?.peer.accept(description)
            case .found(let candidate): other?.take(candidate)
            case .accepted:
                accepted = true
                early.forEach { peer.add($0) }
            case .opened: opened = true
            case .said(let text): heard.append(text ?? "nothing")
            case .closed, .lost: closed = true
            case .unexpected, .failed: wrong = true
            case .gathered: break
            }
        }
        private func take(_ candidate: PeerCandidate) { if accepted { peer.add(candidate) } else { early.append(candidate) } }
    }

    private func until(_ what: String, _ done: () -> Bool) async throws {
        for _ in 0..<1000 where !done() { try await Task.sleep(for: .milliseconds(20)) }
        XCTAssertTrue(done(), what)
    }

    /// Connects, passes one message each way and hangs up.
    private func exchange() async throws {
        let first = End(offers: true), second = End(offers: false)
        (first.other, second.other) = (second, first)
        try await until("open") { first.opened && second.opened }
        first.peer.send(made)
        second.peer.send(made)
        try await until("heard") { first.heard == [made] && second.heard == [made] }
        XCTAssertFalse(first.wrong || second.wrong)
        first.peer.close()
        try await until("closed") { second.closed }
        XCTAssertFalse(first.closed, "A closed end reports nothing")
        second.peer.close()
    }

    func testConnectsPassesMessagesAndEnds() async throws { try await exchange() }

    func testAnEndClosedAtOnceReportsNothing() async throws {
        let end = End(offers: true)
        end.peer.close()
        try await Task.sleep(for: .seconds(1))
        XCTAssertFalse(end.opened || end.closed || end.wrong)
    }

    /// The app's own factory, with a relay that does not answer.
    func testFindsNoWayAroundTheRelay() async throws {
        let relay = RelayServer(urls: ["turn:127.0.0.1:9?transport=udp"], username: "fictional", credential: "fictional")
        var found = 0, described = false
        let peer = WebRtcPeers().connect(relays: [relay], offers: true) { event in
            switch event {
            case .found: found += 1
            case .described: described = true
            default: break
            }
        }
        try await until("described") { described }
        try await Task.sleep(for: .seconds(3))
        XCTAssertEqual(found, 0)
        peer.close()
    }

    /// The library writes to the error output, on a Mac only with this setting. The second half shows that this
    /// test would notice.
    func testTheLibraryWritesNothing() async throws {
        let setting = "logToStdErr" as CFString, app = kCFPreferencesCurrentApplication
        CFPreferencesSetAppValue(setting, kCFBooleanTrue, app)
        defer { CFPreferencesSetAppValue(setting, nil, app) }
        let start = Date()
        let quiet = try await written { try await exchange() }
        XCTAssertEqual(quiet.count, 0, "bytes written")
        let entries = try OSLogStore(scope: .currentProcessIdentifier).getEntries(at: OSLogStore(scope: .currentProcessIdentifier)
            .position(date: start)).compactMap { ($0 as? OSLogEntryLog)?.composedMessage }
        XCTAssertFalse(entries.contains { gives(away: $0) }, "in the system log")

        RTCSetMinDebugLogLevel(.verbose)
        defer { RTCSetMinDebugLogLevel(.none) }
        let loud = try await written { try await exchange() }
        XCTAssertTrue(gives(away: String(decoding: loud, as: UTF8.self)), "\(loud.count) bytes written, none of them telling")
    }

    private func gives(away text: String) -> Bool {
        ["made-up-canary", "candidate", "typ host", "ufrag", "Conn["].contains { text.contains($0) }
    }

    /// Everything this process writes to its output and its error output meanwhile.
    private func written(_ work: () async throws -> Void) async throws -> Data {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: file) }
        FileManager.default.createFile(atPath: file.path, contents: nil)
        let handle = try FileHandle(forWritingTo: file)
        fflush(nil)
        let before = [dup(1), dup(2)]
        dup2(handle.fileDescriptor, 1)
        dup2(handle.fileDescriptor, 2)
        defer {
            fflush(nil)
            for (index, old) in before.enumerated() {
                dup2(old, Int32(index + 1))
                close(old)
            }
        }
        try await work()
        fflush(nil)
        return try Data(contentsOf: file)
    }
}
