import Foundation
import Observation

/// The report about one listing. `receipt` is set while a report is on its way, after one that got no
/// answer, and once it is `sent`. It is dropped after a clear refusal.
struct CorrectionReport: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    var category = CorrectionsModel.categories[0]
    var text = CorrectionText()
    var receipt: String?
    var busy = false
    var sent = false
    /// The catalog key that says what happened.
    var message: String?

    /// An earlier try got no answer, so the server may already have this report.
    var unanswered: Bool { receipt != nil && !busy && !sent }

    var description: String { "CorrectionReport(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

/// Checking one report with a receipt.
struct CorrectionLookup: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    var receipt = ""
    var correction: Correction?
    var busy = false
    var message: String?

    var description: String { "CorrectionLookup(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

/// The answer being written to a reviewer who asked for more.
struct CorrectionFollowUp {
    var text = CorrectionText()
    var busy = false
    var message: String?
}

struct MyCorrections {
    /// Nil until the server has answered.
    var items: [Correction]?
    var page = 1
    var hasNext = false
    var busy = false
    var failure: String?
}

/// What one person writes and reads about listing reports. It holds private text and receipts in memory
/// only: nothing here is saved or logged.
@MainActor @Observable
final class CorrectionsModel {
    /// The choices the web form offers, in its order.
    nonisolated static let categories = ["contact", "hours", "access", "closure", "other"]

    /// By listing.
    private(set) var reports: [String: CorrectionReport] = [:]
    /// By the listing they are on, or "" away from one.
    private(set) var lookups: [String: CorrectionLookup] = [:]
    /// By report.
    private(set) var followUps: [String: CorrectionFollowUp] = [:]
    private(set) var mine = MyCorrections()
    private let api: CorrectionsAPI

    init(api: CorrectionsAPI) {
        self.api = api
    }

    func report(_ uri: String) -> CorrectionReport { reports[uri] ?? CorrectionReport() }
    func lookup(_ place: String) -> CorrectionLookup { lookups[place] ?? CorrectionLookup() }
    func followUp(_ id: String) -> CorrectionFollowUp { followUps[id] ?? CorrectionFollowUp() }

    func edit(_ uri: String, category: String, text: CorrectionText) {
        var report = report(uri)
        guard !report.busy, !report.sent, report.category != category || report.text != text else { return }
        report.category = category
        report.text = text
        report.message = nil
        reports[uri] = report
    }

    func submit(_ uri: String) async {
        var report = report(uri)
        guard !report.busy, !report.sent, report.text.complete else { return }
        // One receipt for this report until the server gives a clear answer.
        let retry = report.receipt != nil
        let receipt = report.receipt ?? Receipt.new()
        report.receipt = receipt
        report.busy = true
        report.message = nil
        reports[uri] = report
        do {
            try await api.submit(receipt: receipt, resourceURI: uri, category: report.category, text: report.text)
            report.sent = true
        } catch let failure as RequestFailure where failure.code == "SUBMISSION_CONFLICT" {
            // The words were changed after a try whose answer was lost: the first ones arrived.
            report.sent = true
            report.message = "corrections.conflict"
        } catch {
            // A refusal stored nothing, unless an earlier try had already been lost on the way back.
            let status = (error as? RequestFailure)?.status ?? 0
            if !retry && (400..<500).contains(status) { report.receipt = nil }
            report.message = Self.failure(error)
        }
        report.busy = false
        reports[uri] = report
        if let receipt = report.receipt { lookups[uri] = CorrectionLookup(receipt: receipt) }
    }

    /// Removes a sent report and its receipt from the app.
    func forget(_ uri: String) {
        reports[uri] = nil
        lookups[uri] = nil
    }

    func edit(receipt: String, at place: String) {
        guard !lookup(place).busy, lookup(place).receipt != receipt else { return }
        lookups[place] = CorrectionLookup(receipt: receipt)
    }

    func check(_ place: String) async {
        var lookup = lookup(place)
        guard !lookup.busy, Receipt.isValid(lookup.receipt) else { return }
        lookup.busy = true
        lookup.message = nil
        lookups[place] = lookup
        do {
            lookup.correction = try await api.status(receipt: Receipt.trimmed(lookup.receipt))
        } catch {
            // Offline keeps what was shown.
            if (error as? RequestFailure)?.code != "OFFLINE" { lookup.correction = nil }
            lookup.message = Self.failure(error)
        }
        lookup.busy = false
        lookups[place] = lookup
    }

    func edit(followUp id: String, text: CorrectionText) {
        guard !followUp(id).busy, followUp(id).text != text else { return }
        followUps[id] = CorrectionFollowUp(text: text)
    }

    /// Answers with the receipt checked at `place`, or as the signed-in member when there is none.
    func respond(to correction: Correction, at place: String?) async {
        var followUp = followUp(correction.id)
        guard !followUp.busy, followUp.text.complete else { return }
        let receipt = place.map { Receipt.trimmed(lookup($0).receipt) }
        followUp.busy = true
        followUp.message = nil
        followUps[correction.id] = followUp
        do {
            try await api.respond(receipt: receipt, to: correction, text: followUp.text)
            followUp = CorrectionFollowUp(message: "corrections.followupSent")
        } catch {
            let failure = error as? RequestFailure
            followUp.message = if failure?.code == "CORRECTION_CHANGED" {
                "corrections.changed"
            } else if (400..<500).contains(failure?.status ?? 0) {
                Self.failure(error)
            } else {
                "corrections.followupUnanswered"
            }
        }
        followUp.busy = false
        followUps[correction.id] = followUp
        // Show what the server has now. After no answer there is nothing to ask yet.
        if followUp.message == "corrections.followupUnanswered" { return }
        if let place { await check(place) } else { await load(mine.page) }
    }

    func load(_ page: Int) async {
        guard !mine.busy else { return }
        mine.busy = true
        mine.failure = nil
        do {
            let loaded = try await api.mine(page: page)
            mine = MyCorrections(items: loaded.items, page: loaded.page, hasNext: loaded.hasNextPage)
        } catch is CancellationError {
            // The screen closed.
            mine.busy = false
        } catch {
            // Offline keeps what was shown.
            if (error as? RequestFailure)?.code != "OFFLINE" { mine = MyCorrections() }
            mine.busy = false
            mine.failure = Self.failure(error)
        }
    }

    private static func failure(_ error: Error) -> String {
        let failure = error as? RequestFailure
        if failure?.status == 429 { return "corrections.rateLimited" }
        return switch failure?.code ?? "" {
        case "RECEIPT_NOT_FOUND": "corrections.receiptUnavailable"
        case "RESOURCE_NOT_FOUND": "corrections.listingUnavailable"
        case "INVALID_CORRECTION": "corrections.invalid"
        case "CORRECTIONS_UNAVAILABLE": "corrections.unavailable"
        case "OFFLINE": "member.offline"
        case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
        case "SESSION_EXPIRED": "auth.expired"
        default: "member.failed"
        }
    }
}

/// Gives each person their own reports. A member's go when they sign out or someone else signs in;
/// those written without signing in stay while the app runs.
@MainActor @Observable
final class CorrectionsKeeper {
    @ObservationIgnored private let http: PrivateHTTP
    @ObservationIgnored private let anyone: CorrectionsModel
    @ObservationIgnored private var own: (member: Member, model: CorrectionsModel)?

    init(http: PrivateHTTP) {
        self.http = http
        anyone = CorrectionsModel(api: CorrectionsAPI(http: http))
    }

    /// Drops what was kept for anyone but `member`.
    func keep(_ member: Member?) {
        if own?.member !== member { own = nil }
    }

    func model(for auth: NativeAuth) -> CorrectionsModel {
        model(member: auth.member, ready: auth.state.phase == .ready)
    }

    /// `member` is who the app holds a session for, and `ready` whether that session was confirmed. A
    /// member who cannot be confirmed for now keeps their reports, but they are not shown.
    func model(member: Member?, ready: Bool) -> CorrectionsModel {
        keep(member)
        guard let member, ready else { return anyone }
        if let own { return own.model }
        let model = CorrectionsModel(api: CorrectionsAPI(http: http, member: member.api))
        own = (member, model)
        return model
    }
}
