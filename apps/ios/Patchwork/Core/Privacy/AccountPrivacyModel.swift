import Foundation
import Observation

/// The two ways to close an account. The server removes the same data for both. Deleting also needs a
/// sign-in from the last five minutes.
enum CloseAccount: CaseIterable {
    case deactivate, delete

    /// The sign-in message once the server confirms.
    var notice: String { self == .delete ? "CLOSED_DELETED" : "CLOSED_DEACTIVATED" }

    /// Only an answer that names its reason counts as a refusal. Anything unclear may have closed the account.
    func request(_ api: MemberAPI, idempotencyKey: String) async -> Closure {
        struct Body: Encodable { let confirmDeletion: Bool? }
        struct Answer: Decodable { let status: String }
        do {
            let answer: Answer = try await api.send("POST", self == .delete ? "/account/delete" : "/account/deactivate",
                body: Body(confirmDeletion: self == .delete ? true : nil), idempotencyKey: idempotencyKey)
            return answer.status == "deactivated" ? .confirmed : .unanswered
        } catch let failure as RequestFailure {
            switch (failure.code, failure.status) {
            case ("REQUEST_FAILED", _), ("INVALID_RESPONSE", _), ("OFFLINE", _): return .unanswered
            case ("ACCOUNT_DEACTIVATED", _): return .alreadyClosed
            case (AccountPrivacyModel.stepUp, _), ("MAINTENANCE_MODE_ACTIVE", _): return .refused(failure.code)
            case (_, 401): return .sessionEnded(failure.code)
            case (_, 400..<500): return .refused(failure.code)
            default: return .unanswered
            }
        } catch { return .unanswered }
    }
}

/// The data export and the closure of one signed-in person's account, for their screen only. The export is
/// never part of this object.
@MainActor @Observable
final class AccountPrivacyModel {
    enum Work { case exporting, closing, checking }
    /// Where a request to close the account stands. After `unknown` nobody can say yet whether it worked.
    enum Step: Equatable { case asking, refused(String), unknown, stillOpen }

    nonisolated static let stepUp = "ACCOUNT_DELETION_STEP_UP_REQUIRED"

    private(set) var work: Work?
    /// The file to share, while the share sheet is open.
    private(set) var sharing: URL?
    /// The catalog key that says how the export went.
    private(set) var exportMessage: String?
    private(set) var choice: CloseAccount?
    private(set) var step = Step.asking
    var understood = false

    let did: String
    private let api: MemberAPI
    private let auth: NativeAuth
    private let file: AccountExportFile
    @ObservationIgnored private var onScreen = false
    @ObservationIgnored private var keys: [CloseAccount: String] = [:]

    init(member: Member, auth: NativeAuth, file: AccountExportFile) {
        did = member.did
        api = member.api
        self.auth = auth
        self.file = file
    }

    // MARK: Export

    func opened() { onScreen = true }

    /// Nobody can finish sharing once the screen is gone.
    func closed() {
        onScreen = false
        if sharing != nil { endSharing() }
    }

    func export() async {
        guard work == nil, sharing == nil else { return }
        work = .exporting
        exportMessage = nil
        defer { work = nil }
        do {
            let content = try await api.download("/account/export")
            guard Self.isExport(content, of: did) else { throw RequestFailure(code: "INVALID_RESPONSE") }
            // The person left or signed out while this ran, so nobody waits for the file.
            guard onScreen, api.token() != nil else { throw CancellationError() }
            guard let copy = try? file.write(content, for: did) else {
                exportMessage = "privacy.exportNotPrepared"
                return
            }
            sharing = copy
        } catch let failure as RequestFailure {
            exportMessage = failure.code == "INVALID_RESPONSE" ? "privacy.exportIncomplete"
                : Self.message(failure.code) ?? "privacy.exportFailed"
        } catch {
            exportMessage = "privacy.exportInterrupted"
        }
    }

    /// The share sheet closed, after sharing or without it.
    func endSharing(failed: Bool = false) {
        guard sharing != nil else { return }
        sharing = nil
        exportMessage = !file.remove() ? "privacy.exportLeftover"
            : failed ? "privacy.exportNotShared" : "privacy.exportEnded"
    }

    /// A sign-in page, a cut-off answer or someone else's data must not be shared as this person's export.
    private static func isExport(_ content: Data, of did: String) -> Bool {
        let export = (try? JSONSerialization.jsonObject(with: content)) as? [String: Any]
        return export?["formatVersion"] is String && export?["data"] is [String: Any]
            && (export?["subject"] as? [String: Any])?["did"] as? String == did
    }

    // MARK: Closing the account

    func choose(_ action: CloseAccount?) {
        // Without an answer there is nothing to cancel or swap: the account may already be closed.
        guard work == nil, step != .unknown else { return }
        choice = action
        understood = false
        step = .asking
    }

    /// Sends the request, or the same one again after a lost answer.
    func confirm() async {
        guard let action = choice, work == nil, action != .delete || understood else { return }
        let key = keys[action] ?? UUID().uuidString
        keys[action] = key
        work = .closing
        defer { work = nil }
        let answer = await auth.close(notice: action.notice) { [api] in await action.request(api, idempotencyKey: key) }
        switch answer {
        // The Account tab says what happened, and this screen is closed.
        case .confirmed, .alreadyClosed: (choice, step, understood) = (nil, .asking, false)
        case .unanswered: step = .unknown
        // This says nothing about an earlier request, unless it came from a session that still works.
        case .refused(let code), .sessionEnded(let code):
            if step != .unknown || code == Self.stepUp { step = .refused(code) }
        }
    }

    func check() async {
        guard work == nil, step == .unknown else { return }
        work = .checking
        defer { work = nil }
        if await auth.isStillOpen() { step = .stillOpen }
    }

    func signInAgain() async {
        guard work == nil else { return }
        await auth.signInAgain()
    }

    /// The catalog key that says why the account was not closed.
    var refusalMessage: String? {
        guard case .refused(let code) = step, code != Self.stepUp else { return nil }
        return Self.message(code) ?? "member.failed"
    }

    private static func message(_ code: String) -> String? {
        switch code {
        case "OFFLINE": "member.offline"
        case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
        case "CURRENT_POLICY_CONSENT_REQUIRED": "member.consentRequired"
        case _ where RequestFailure(code: code).endsSession: "auth.expired"
        default: nil
        }
    }
}
