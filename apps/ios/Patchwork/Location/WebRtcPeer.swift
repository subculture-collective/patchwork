import Foundation
import os
import WebRTC
#if SWIFT_PACKAGE
@testable import PatchworkCore
#endif

/// Connects two phones through the relay. This file is the only one that knows the WebRTC library.
struct WebRtcPeers: PeerFactory {
    func connect(relays: [RelayServer], offers: Bool, report: @escaping @MainActor (PeerEvent) -> Void) -> LocationPeer {
        let configuration = RTCConfiguration()
        configuration.iceServers = relays.map {
            RTCIceServer(urlStrings: $0.urls, username: $0.username, credential: $0.credential)
        }
        configuration.iceTransportPolicy = .relay
        return WebRtcPeer(configuration, offers: offers, report: report)
    }
}

/// One peer connection with its data channel. The app never makes one directly, because only `WebRtcPeers` limits
/// the connection to the relay. `PeerTests` does, to connect two of them inside one process.
///
/// The library's calls wait for its own threads, so they run on `work`. What it says goes to the main thread in
/// order. What goes wrong is reported without its text, which can hold addresses.
final class WebRtcPeer: NSObject, LocationPeer {
    private static let label = "exact-location"
    private static let library: RTCPeerConnectionFactory = {
        // The library writes network addresses to the error output, unless it is told not to.
        RTCSetMinDebugLogLevel(.none)
        RTCInitializeSSL()
        return RTCPeerConnectionFactory()
    }()

    private let offers: Bool
    private let report: @MainActor (PeerEvent) -> Void
    private let work = DispatchQueue(label: WebRtcPeer.label)
    private let ended = OSAllocatedUnfairLock(initialState: false)
    private let isOpen = OSAllocatedUnfairLock(initialState: false)
    private let channel = OSAllocatedUnfairLock<RTCDataChannel?>(uncheckedState: nil)
    /// Used only on `work`.
    private var connection: RTCPeerConnection?

    init(_ configuration: RTCConfiguration, offers: Bool, report: @escaping @MainActor (PeerEvent) -> Void) {
        self.offers = offers
        self.report = report
        super.init()
        onWork { peer in
            guard let made = Self.library.peerConnection(with: configuration, constraints: Self.noConstraints, delegate: peer) else {
                return peer.tell(.failed)
            }
            peer.connection = made
            guard offers else { return }
            let ordered = RTCDataChannelConfiguration()
            ordered.isOrdered = true
            guard let channel = made.dataChannel(forLabel: Self.label, configuration: ordered) else { return peer.tell(.failed) }
            peer.use(channel)
            peer.describe(made)
        }
    }

    func accept(_ description: PeerDescription) {
        onWork { peer in
            guard let made = peer.connection else { return }
            let remote = RTCSessionDescription(type: description.offer ? .offer : .answer, sdp: description.sdp)
            made.setRemoteDescription(remote) { error in
                guard error == nil else { return peer.tell(.failed) }
                peer.tell(.accepted)
                if description.offer { peer.onWork { $0.describe(made) } }
            }
        }
    }

    private func describe(_ made: RTCPeerConnection) {
        let created: (RTCSessionDescription?, Error?) -> Void = { [self] own, _ in
            guard let own else { return tell(.failed) }
            onWork { peer in
                made.setLocalDescription(own) { error in
                    guard error == nil else { return peer.tell(.failed) }
                    peer.tell(.described(PeerDescription(offer: peer.offers, sdp: own.sdp)))
                }
            }
        }
        if offers {
            made.offer(for: Self.noConstraints, completionHandler: created)
        } else {
            made.answer(for: Self.noConstraints, completionHandler: created)
        }
    }

    func add(_ candidate: PeerCandidate) {
        onWork { peer in
            let remote = RTCIceCandidate(sdp: candidate.text, sdpMLineIndex: Int32(clamping: candidate.line ?? 0),
                                         sdpMid: candidate.mid)
            // One that cannot be used leaves the others. If none works, the attempt runs out of time.
            peer.connection?.add(remote) { _ in }
        }
    }

    func send(_ text: String) {
        onWork { peer in
            let sent = peer.channel.withLockUnchecked { $0 }?.sendData(RTCDataBuffer(data: Data(text.utf8), isBinary: false))
            if sent != true { peer.tell(.failed) }
        }
    }

    func close() {
        let first = ended.withLock { ended in
            defer { ended = true }
            return !ended
        }
        guard first else { return }
        // After any step that is under way, so a connection it was still making is closed too.
        work.async { [self] in
            channel.withLockUnchecked { $0 }?.close()
            connection?.close()
            channel.withLockUnchecked { $0 = nil }
            connection = nil
        }
    }

    private static var noConstraints: RTCMediaConstraints {
        RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
    }

    private var isEnded: Bool { ended.withLock { $0 } }

    private func onWork(_ step: @escaping (WebRtcPeer) -> Void) {
        work.async { [self] in if !isEnded { step(self) } }
    }

    private func tell(_ event: PeerEvent) {
        DispatchQueue.main.async { [self] in
            MainActor.assumeIsolated { if !isEnded { report(event) } }
        }
    }

    private func use(_ value: RTCDataChannel) {
        channel.withLockUnchecked { $0 = value }
        value.delegate = self
        // It can be open already, and then nothing else says so.
        if value.readyState == .open { open() }
    }

    private func open() {
        let first = isOpen.withLock { isOpen in
            defer { isOpen = true }
            return !isOpen
        }
        if first { tell(.opened) }
    }
}

extension WebRtcPeer: RTCDataChannelDelegate {
    func dataChannelDidChangeState(_ dataChannel: RTCDataChannel) {
        switch dataChannel.readyState {
        case .open: open()
        case .closing, .closed: tell(.closed)
        default: break
        }
    }

    func dataChannel(_ dataChannel: RTCDataChannel, didReceiveMessageWith buffer: RTCDataBuffer) {
        // No character takes more than three bytes for each unit counted.
        let isText = !buffer.isBinary && buffer.data.count <= LocationAttempt.messageLength * 3
        tell(.said(isText ? String(data: buffer.data, encoding: .utf8) : nil))
    }
}

extension WebRtcPeer: RTCPeerConnectionDelegate {
    func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        tell(.found(PeerCandidate(text: candidate.sdp, mid: candidate.sdpMid, line: Int(candidate.sdpMLineIndex))))
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {
        if newState == .complete { tell(.gathered) }
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCPeerConnectionState) {
        if newState == .disconnected || newState == .failed { tell(.lost) }
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {
        let isFirst = channel.withLockUnchecked { $0 == nil }
        if offers || !isFirst || dataChannel.label != Self.label { tell(.unexpected) } else { use(dataChannel) }
    }

    func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
}
