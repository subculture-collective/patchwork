import Foundation
import Observation

/// How far a report or a block has come.
struct SafetyProgress: Equatable {
    var busy = false
    /// An earlier try had no answer and may have arrived.
    var unconfirmed = false
    var done = false
    /// Catalog keys that say what happened, or why the last try failed.
    var messages: [String] = []
}

/// A report being written about the post or profile at `uri`. What it says is private.
struct SafetyReport: Equatable, Unprinted {
    let uri: String
    var reason: ReportReason?
    var details = ""
    var progress = SafetyProgress()

    var text: String { details.trimmingCharacters(in: .whitespacesAndNewlines) }
    var tooLong: Bool { text.utf16.count > SafetyAPI.detailsLimit }
}

struct SafetyBlock: Equatable, Unprinted {
    let did: String
    /// How the screen that asked names this person, if it does.
    let name: String?
    var progress = SafetyProgress()
}

/// Which screen shows the question: the app's own, or a sheet that already covers it.
enum SafetyHost { case shell, sheet }

/// Reports and blocks by one signed-in person. A block replaces the `Member` to clear every other screen, and
/// this moves to the new one, so that it can still say how the block went. It goes away with the session.
@MainActor @Observable
final class SafetyModel: CustomReflectable {
    private(set) var report: SafetyReport?
    private(set) var block: SafetyBlock?
    private(set) var host: SafetyHost?
    /// Who was blocked since this person signed in here. The server has no list to read.
    private(set) var blocked: Set<String> = []

    let did: String
    private let api: SafetyAPI
    private let startOver: () -> Void
    @ObservationIgnored private var reportKey = ""
    /// One key for each person until the server confirms the block, also after its question was closed.
    @ObservationIgnored private var blockKeys: [String: String] = [:]

    init(api: SafetyAPI, did: String, startOver: @escaping () -> Void) {
        self.api = api
        self.did = did
        self.startOver = startOver
    }

    /// A dump of this object shows nothing of what is reported.
    nonisolated var customMirror: Mirror { Mirror(self, children: [:]) }

    var progress: SafetyProgress { report?.progress ?? block?.progress ?? SafetyProgress() }

    func startReport(_ uri: String, in host: SafetyHost = .shell) {
        guard !progress.busy, let author = SafetyAPI.author(of: uri), author != did else { return }
        reportKey = UUID().uuidString
        (report, block, self.host) = (SafetyReport(uri: uri), nil, host)
    }

    func edit(reason: ReportReason?, details: String) {
        // A try without an answer may have arrived, so only the same words may follow it.
        guard var report, !report.progress.busy, !report.progress.unconfirmed, !report.progress.done else { return }
        (report.reason, report.details, report.progress) = (reason, details, SafetyProgress())
        self.report = report
    }

    func sendReport() async {
        guard let report, let reason = report.reason, !report.tooLong else { return }
        let before = report.progress
        guard !before.busy, !before.done else { return }
        self.report?.progress = SafetyProgress(busy: true, unconfirmed: before.unconfirmed)
        do {
            let created = try await api.report(report.uri, reason: reason, details: report.text, key: reportKey)
            // What was written is not needed any more.
            self.report = SafetyReport(uri: report.uri, progress: SafetyProgress(
                done: true, messages: [created ? "safety.reported" : "safety.reportedAlready"]))
        } catch {
            self.report?.progress = Self.failed(error, before, refused: "safety.reportRefused",
                                                unconfirmed: "safety.reportUnconfirmed")
        }
    }

    func startBlock(_ did: String, name: String?, in host: SafetyHost = .shell) {
        guard !progress.busy, did != self.did else { return }
        let waiting = blockKeys[did] != nil
        let progress = SafetyProgress(unconfirmed: waiting, messages: waiting ? ["safety.blockUnconfirmed"] : [])
        (report, block, self.host) = (nil, SafetyBlock(did: did, name: name, progress: progress), host)
    }

    func confirmBlock() async {
        guard let block else { return }
        let before = block.progress
        guard !before.busy, !before.done else { return }
        let key = blockKeys[block.did] ?? UUID().uuidString
        self.block?.progress = SafetyProgress(busy: true, unconfirmed: before.unconfirmed)
        do {
            let created = try await api.block(block.did, key: key)
            blockKeys[block.did] = nil
            blocked.insert(block.did)
            self.block?.progress = SafetyProgress(
                done: true, messages: [created ? "safety.blocked" : "safety.blockedAlready"])
            startOver()
        } catch {
            let progress = Self.failed(error, before, refused: "safety.blockRefused",
                                       unconfirmed: "safety.blockUnconfirmed")
            self.block?.progress = progress
            guard progress.unconfirmed else { return }
            blockKeys[block.did] = key
            // The block may stand, so nothing of that person stays on screen until the server is asked again.
            startOver()
        }
    }

    /// Closes the open question. Nothing written in it is kept.
    func close() {
        guard !progress.busy else { return }
        (report, block, host) = (nil, nil, nil)
    }

    /// After a clear refusal nothing was saved, unless a try `before` it had no answer and had arrived.
    private static func failed(_ error: Error, _ before: SafetyProgress, refused: String,
                               unconfirmed: String) -> SafetyProgress {
        let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
        let paused = failure.code == "MAINTENANCE_MODE_ACTIVE"
        guard paused || 400..<500 ~= failure.status else {
            return SafetyProgress(unconfirmed: true, messages: [unconfirmed])
        }
        let why = switch failure.code {
        case _ where failure.status == 429: "safety.tooMany"
        case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
        case "CURRENT_POLICY_CONSENT_REQUIRED": "member.consentRequired"
        case "ACCOUNT_DEACTIVATED": "auth.deactivated"
        case _ where failure.status == 401: "auth.expired"
        // "Not sent" would be wrong while an earlier try may have arrived.
        default: before.unconfirmed ? unconfirmed : refused
        }
        return SafetyProgress(unconfirmed: before.unconfirmed,
                              messages: before.unconfirmed && why != unconfirmed ? [why, unconfirmed] : [why])
    }
}
