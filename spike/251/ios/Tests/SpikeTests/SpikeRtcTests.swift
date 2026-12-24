import Foundation
import WebRTC
import XCTest

/// Throwaway evidence for issue #251: iOS WebRTC against the real web component.
final class SpikeRtcTests: XCTestCase {
    private var peer: Peer?
    override func setUp() { continueAfterFailure = false }
    override func tearDown() { peer?.close(); peer = nil }

    func testA_directWebOffers() throws { try exchange("direct, web offers", "offerer", "direct") }
    func testB_directNativeOffers() throws { try exchange("direct, native offers", "answerer", "direct") }
    func testC_relayWebOffers() throws { try exchange("relay only, web offers", "offerer", "relay") }
    func testD_relayNativeOffers() throws { try exchange("relay only, native offers", "answerer", "relay") }

    func testF_webRefusesWrongProof() throws { try refusedByWeb("web refuses wrong native proof") { $0.sendAuth("not-the-proof") } }
    func testG_webRefusesBinaryProof() throws { try refusedByWeb("web refuses proof sent as binary") { $0.sendAuth($0.proof, binary: true) } }
    func testH_webRefusesLocationFirst() throws { try refusedByWeb("web refuses location before proof") { $0.sendLocation() } }

    func testI_nativeRefusesWrongProof() throws {
        let peer = try connect("native refuses wrong web proof", "offerer", "direct", webProof: "wrong")
        try peer.pumpUntil(30) { peer.refused }
        XCTAssertFalse(peer.authenticated)
        try peer.finish("refused by native")
    }

    func testJ_expiredRelayCredential() throws {
        let peer = try connect("expired relay credential", "offerer", "relay-expired", authenticate: false)
        let opened = try peer.pump(for: 25) { peer.open }
        try peer.finish(opened ? "OPENED" : "no channel; native state \(peer.state), relay candidates \(peer.candidateCount), error codes \(Set(peer.errors))")
        XCTAssertFalse(opened)
    }

    /// Observation only: a default browser hides its address behind a .local name.
    func testK_mdnsObservation() throws {
        let peer = try connect("direct, browser hides address (mDNS)", "offerer", "direct", browser: "chromium-mdns", authenticate: false)
        let opened = try peer.pump(for: 40) { peer.open }
        try peer.finish(opened ? "opened" : "no channel; native state \(peer.state)")
    }

    func testL_emptyCandidate() throws {
        let peer = try connect("empty candidate", "offerer", "direct", authenticate: false)
        try peer.pumpUntil(30) { peer.open }
        let done = DispatchSemaphore(value: 0)
        var outcome = "no answer"
        peer.connection.add(RTCIceCandidate(sdp: "", sdpMLineIndex: 0, sdpMid: "0")) { error in
            outcome = error == nil ? "accepted" : "error"
            done.signal()
        }
        _ = done.wait(timeout: .now() + 5)
        try peer.finish("empty candidate string: \(outcome)")
    }

    private func exchange(_ name: String, _ webRole: String, _ transport: String) throws {
        let peer = try connect(name, webRole, transport)
        try peer.pumpUntil(45) { try peer.authenticated && peer.webText().contains("Encrypted peer channel active") }
        peer.sendLocation()
        try peer.pumpUntil(10) { try peer.webText().contains("0.500000, -30.250000") }
        _ = try call("/spike/share", ["connectionId": peer.id])
        try peer.pumpUntil(15) { peer.location != nil }
        XCTAssertEqual(peer.location?["latitude"] as? Double, 1.25)
        XCTAssertEqual(peer.location?["longitude"] as? Double, -31.5)
        try peer.finish("proof accepted both ways, synthetic location both ways, label=\(peer.channel?.label ?? "")")
    }

    private func refusedByWeb(_ name: String, first: (Peer) -> Void) throws {
        let peer = try connect(name, "answerer", "direct", authenticate: false)
        try peer.pumpUntil(30) { peer.open }
        first(peer)
        try peer.pumpUntil(15) { try peer.webText().contains("received invalid data") }
        try peer.pumpUntil(15) { peer.closed }
        try peer.finish("refused by web, channel closed")
    }

    private func connect(_ name: String, _ webRole: String, _ transport: String, browser: String = "chromium",
                         webProof: String = "good", authenticate: Bool = true) throws -> Peer {
        let created = try call("/spike/scenario", ["name": name, "webRole": webRole, "transport": transport,
                                                   "browser": browser, "webProof": webProof])
        let peer = Peer(id: created["connectionId"] as! String, authenticate: authenticate)
        self.peer = peer
        try peer.start()
        return peer
    }
}

private struct Failure: Error, CustomStringConvertible { let description: String }

/// Plain sockets and HTTP/1.0, so App Transport Security in the test host plays no part.
private func call(_ path: String, _ body: [String: Any]?, actor: String? = nil) throws -> [String: Any] {
    let socket = Darwin.socket(AF_INET, SOCK_STREAM, 0)
    defer { Darwin.close(socket) }
    var timeout = timeval(tv_sec: 60, tv_usec: 0)
    setsockopt(socket, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
    var address = sockaddr_in()
    address.sin_family = sa_family_t(AF_INET)
    address.sin_port = in_port_t(47251).bigEndian
    address.sin_addr.s_addr = inet_addr("127.0.0.1")
    let connected = withUnsafePointer(to: &address) {
        $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.connect(socket, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
    }
    guard connected == 0 else { throw Failure(description: "cannot reach harness: errno \(errno)") }
    let payload = try body.map { try JSONSerialization.data(withJSONObject: $0) } ?? Data()
    var head = "\(body == nil ? "GET" : "POST") \(path) HTTP/1.0\r\nHost: localhost\r\n"
    if let actor { head += "x-spike-actor: native:\(actor)\r\n" }
    if body != nil { head += "Content-Type: application/json\r\nContent-Length: \(payload.count)\r\n" }
    let bytes = [UInt8](Data((head + "\r\n").utf8) + payload)
    var sent = 0
    while sent < bytes.count {
        let count = bytes[sent...].withUnsafeBytes { Darwin.send(socket, $0.baseAddress, $0.count, 0) }
        guard count > 0 else { throw Failure(description: "send failed") }
        sent += count
    }
    var received = Data()
    var buffer = [UInt8](repeating: 0, count: 65_536)
    while true {
        let count = Darwin.recv(socket, &buffer, buffer.count, 0)
        if count <= 0 { break }
        received.append(contentsOf: buffer[0..<count])
    }
    guard let split = received.range(of: Data("\r\n\r\n".utf8)) else { throw Failure(description: "\(path): no response") }
    let status = String(decoding: received[..<split.lowerBound], as: UTF8.self).components(separatedBy: "\r\n")[0]
    let content = received[split.upperBound...]
    guard status.contains(" 200 ") else { throw Failure(description: "\(path): \(status) \(String(decoding: content, as: UTF8.self))") }
    return try JSONSerialization.jsonObject(with: Data(content)) as? [String: Any] ?? [:]
}

private let factory: RTCPeerConnectionFactory = {
    RTCInitializeSSL()
    return RTCPeerConnectionFactory()
}()

private final class Peer: NSObject, RTCPeerConnectionDelegate, RTCDataChannelDelegate {
    let id: String
    let authenticate: Bool
    var connection: RTCPeerConnection!
    var session: [String: Any] = [:]
    var proof: String { session["participantProof"] as! String }
    private let lock = NSRecursiveLock()
    private var outgoing: [(String, [String: Any])] = []
    private var waiting: [RTCIceCandidate] = []
    private var after = 0
    private var finished = false
    // Written on WebRTC's thread and read by the test's polling loop.
    var channel: RTCDataChannel?
    var open = false, closed = false, authenticated = false, refused = false
    var location: [String: Any]?
    var state = "new"
    var candidateCount = 0
    var errors: [Int] = []

    init(id: String, authenticate: Bool) { self.id = id; self.authenticate = authenticate }

    func start() throws {
        _ = try call("/location/consent", ["connectionId": id, "consent": true], actor: id)
        let deadline = Date().addingTimeInterval(20)
        while true {
            if let value = try call("/location/session?connectionId=\(id)&after=0", nil, actor: id)["session"] as? [String: Any] {
                session = value
                break
            }
            guard Date() < deadline else { throw Failure(description: "no session") }
            Thread.sleep(forTimeInterval: 0.2)
        }
        let configuration = RTCConfiguration()
        configuration.sdpSemantics = .unifiedPlan
        configuration.iceServers = (session["iceServers"] as? [[String: Any]] ?? []).map {
            RTCIceServer(urlStrings: $0["urls"] as! [String], username: $0["username"] as? String, credential: $0["credential"] as? String)
        }
        if session["iceTransportPolicy"] as? String == "relay" { configuration.iceTransportPolicy = .relay }
        connection = factory.peerConnection(with: configuration, constraints: constraints, delegate: self)
        if session["role"] as? String == "offerer" {
            let settings = RTCDataChannelConfiguration()
            settings.isOrdered = true
            wire(connection.dataChannel(forLabel: "exact-location", configuration: settings)!)
            try describe(offer: true)
        }
    }

    private var constraints: RTCMediaConstraints { RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil) }

    private func describe(offer: Bool) throws {
        var created: RTCSessionDescription?
        try wait { done in
            let finish: (RTCSessionDescription?, Error?) -> Void = { created = $0; done($1) }
            if offer { connection.offer(for: constraints, completionHandler: finish) }
            else { connection.answer(for: constraints, completionHandler: finish) }
        }
        let description = created!
        try wait { connection.setLocalDescription(description, completionHandler: $0) }
        queue("description", ["type": RTCSessionDescription.string(for: description.type), "sdp": description.sdp])
    }

    private func wait(_ run: (@escaping (Error?) -> Void) -> Void) throws {
        let done = DispatchSemaphore(value: 0)
        var failure: Error?
        run { failure = $0; done.signal() }
        guard done.wait(timeout: .now() + 15) == .success else { throw Failure(description: "SDP timeout") }
        if let failure { throw failure }
    }

    private func queue(_ kind: String, _ payload: [String: Any]) {
        lock.lock(); outgoing.append((kind, payload)); lock.unlock()
    }

    private func wire(_ value: RTCDataChannel) {
        value.delegate = self
        channel = value
        if value.readyState == .open { opened() }
    }

    private func opened() {
        lock.lock(); defer { lock.unlock() }
        guard !open else { return }
        open = true
        if authenticate { sendAuth(proof) }
    }

    func sendAuth(_ value: String, binary: Bool = false) { send(["kind": "auth", "proof": value], binary: binary) }
    func sendLocation() {
        send(["kind": "location", "latitude": 0.5, "longitude": -30.25, "capturedAt": ISO8601DateFormatter().string(from: Date())])
    }
    private func send(_ value: [String: Any], binary: Bool = false) {
        let data = try! JSONSerialization.data(withJSONObject: value)
        XCTAssertTrue(channel!.sendData(RTCDataBuffer(data: data, isBinary: binary)))
    }

    /// One round of what the web client's half-second poll does.
    private func pump() throws {
        lock.lock(); let batch = outgoing; outgoing = []; lock.unlock()
        for (kind, payload) in batch {
            _ = try call("/location/signal", ["connectionId": id, "sessionId": session["id"]!, "kind": kind, "payload": payload], actor: id)
        }
        let current = try call("/location/session?connectionId=\(id)&after=\(after)", nil, actor: id)["session"] as? [String: Any]
        for signal in current?["signals"] as? [[String: Any]] ?? [] {
            let payload = signal["payload"] as! [String: Any]
            switch signal["kind"] as? String {
            case "description":
                let type = RTCSessionDescription.type(for: payload["type"] as! String)
                try wait { connection.setRemoteDescription(RTCSessionDescription(type: type, sdp: payload["sdp"] as! String), completionHandler: $0) }
                for candidate in waiting { connection.add(candidate) { _ in } }
                waiting = []
                if type == .offer { try describe(offer: false) }
            case "candidate":
                let text = payload["candidate"] as! String
                guard !text.isEmpty else { break }
                let candidate = RTCIceCandidate(sdp: text, sdpMLineIndex: Int32(payload["sdpMLineIndex"] as? Int ?? 0), sdpMid: payload["sdpMid"] as? String)
                if connection.remoteDescription == nil { waiting.append(candidate) } else { connection.add(candidate) { _ in } }
            default: break
            }
            after = max(after, signal["sequence"] as! Int)
        }
    }

    func pump(for seconds: Double, until done: () throws -> Bool) throws -> Bool {
        let deadline = Date().addingTimeInterval(seconds)
        while Date() < deadline {
            if try done() { return true }
            try pump()
            Thread.sleep(forTimeInterval: 0.25)
        }
        return try done()
    }

    func pumpUntil(_ seconds: Double, _ done: () throws -> Bool) throws {
        if try pump(for: seconds, until: done) { return }
        let summary = "state=\(state) open=\(open) authenticated=\(authenticated)"
        try finish("FAILED: \(summary)")
        throw Failure(description: "timed out: \(summary)")
    }

    func webText() throws -> String { try call("/spike/web", ["connectionId": id])["text"] as? String ?? "" }

    func finish(_ outcome: String) throws {
        guard !finished else { return }
        finished = true
        #if targetEnvironment(simulator)
        let platform = "ios-simulator"
        #else
        let platform = "macos"
        #endif
        _ = try call("/spike/finish", ["connectionId": id, "platform": platform, "outcome": outcome])
    }

    func close() { connection?.close() }

    func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {
        switch dataChannel.readyState {
        case .open: opened()
        case .closing, .closed: closed = true
        default: break
        }
    }
    func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        let message = buffer.isBinary || buffer.data.count > 2_048 ? nil
            : try? JSONSerialization.jsonObject(with: buffer.data) as? [String: Any]
        if message?["kind"] as? String == "auth", message?["proof"] as? String == session["expectedPeerProof"] as? String {
            authenticated = true
        } else if message?["kind"] as? String == "location", authenticated {
            location = message
        } else {
            refused = true
        }
    }
    func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) { wire(dataChannel) }
    func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        candidateCount += 1
        queue("candidate", ["candidate": candidate.sdp, "sdpMid": candidate.sdpMid ?? NSNull() as Any,
                            "sdpMLineIndex": Int(candidate.sdpMLineIndex), "usernameFragment": NSNull()])
    }
    func peerConnection(_ peerConnection: RTCPeerConnection, didFailToGatherIceCandidate event: RTCIceCandidateErrorEvent) {
        errors.append(Int(event.errorCode))
    }
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {
        if newState == .complete { queue("end-of-candidates", [:]) }
    }
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCPeerConnectionState) {
        state = "\(["new", "connecting", "connected", "disconnected", "failed", "closed"][newState.rawValue])"
    }
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
}
