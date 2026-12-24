import Foundation
import Observation

enum ServiceState: Equatable {
    case unchecked, running
    /// Changes are paused. The text is what moderators wrote about it, and may be empty.
    case paused(String)
    /// The server answered, but not in a way this app can read.
    case unclear
    case unreachable

    /// The catalog key that says it.
    var words: String {
        switch self {
        case .unchecked: "safety.serviceUnchecked"
        case .running: "safety.serviceRunning"
        case .paused: "safety.servicePaused"
        case .unclear: "safety.serviceUnclear"
        case .unreachable: "safety.serviceUnreachable"
        }
    }

    /// What to say above every screen. Nothing when no change is known to be at risk.
    var warning: String? {
        switch self {
        case .paused, .unclear: words
        case .unchecked, .running, .unreachable: nil
        }
    }
}

/// Whether Patchwork is paused. Anyone may ask, so no session is sent.
@MainActor @Observable
final class ServiceMonitor {
    private(set) var state = ServiceState.unchecked
    private(set) var checking = false
    private let http: PrivateHTTP
    @ObservationIgnored private var askedAgain = false

    init(http: PrivateHTTP) { self.http = http }

    var paused: Bool { if case .paused = state { true } else { false } }

    func check() async {
        guard !checking else {
            // The answer on its way may be older than what this caller just did.
            askedAgain = true
            return
        }
        checking = true
        defer { checking = false }
        repeat {
            askedAgain = false
            await ask()
        } while askedAgain
    }

    private func ask() async {
        do {
            let answer: Answer = try await http.call("GET", "/status")
            state = answer.maintenance.active ? .paused(answer.maintenance.message) : .running
        } catch let failure as RequestFailure {
            // A pause ends when the server says so, not when it cannot be asked.
            if !paused { state = failure.code == "OFFLINE" ? .unreachable : .unclear }
        } catch {
            // The app stopped waiting for the answer.
        }
    }

    private struct Answer: Decodable {
        struct Maintenance: Decodable {
            enum Key: CodingKey { case active, publicMessage }
            /// Only a real true or false counts. Anything else must not pass for normal service.
            let active: Bool
            let message: String

            init(from decoder: Decoder) throws {
                let values = try decoder.container(keyedBy: Key.self)
                active = try values.decode(Bool.self, forKey: .active)
                let written = (try? values.decode(String.self, forKey: .publicMessage)) ?? ""
                message = String(written.trimmingCharacters(in: .whitespacesAndNewlines).prefix(300))
            }
        }
        let maintenance: Maintenance
    }
}
