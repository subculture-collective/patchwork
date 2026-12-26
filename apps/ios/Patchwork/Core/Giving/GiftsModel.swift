import Foundation
import Observation

/// What "Your gifts" shows one signed-in person. It lives only as long as that screen, and nothing in it is saved.
@MainActor @Observable
final class GiftsModel {
    enum Period: Equatable { case renews(String), ends(String) }

    /// Nil until the server has answered, and again after a read that failed.
    private(set) var history: GiftHistory?
    private(set) var busy = false
    /// A catalog key that says why the gifts could not be read.
    private(set) var failure: String?
    /// Only the answer to the newest read is shown.
    @ObservationIgnored private var asked = 0
    private let api: GivingAPI

    init(api: GivingAPI) {
        self.api = api
    }

    func load() async {
        asked += 1
        let ticket = asked
        busy = true
        failure = nil
        do {
            let found = try await api.history()
            guard ticket == asked else { return }
            history = found
        } catch is CancellationError {
            // The screen closed.
        } catch {
            guard ticket == asked else { return }
            history = nil
            failure = Self.failure((error as? RequestFailure)?.code ?? "")
        }
        if ticket == asked { busy = false }
    }

    static func failure(_ code: String) -> String {
        // A server without payment settings answers this to every giving request.
        if code == "PAYMENTS_UNAVAILABLE" { return "giving.unavailable" }
        let known = OffersModel.failure(code)
        return known == "member.failed" ? "giving.loadFailed" : known
    }

    /// A status of a gift made once. One this version does not know is never shown as one it knows.
    static func giftStatus(_ status: String) -> String {
        switch status {
        case "pending": "giving.statusPending"
        case "succeeded": "giving.statusSucceeded"
        case "failed": "giving.statusFailed"
        case "refunded": "giving.statusRefunded"
        case "disputed": "giving.statusDisputed"
        default: "giving.statusUnknown"
        }
    }

    static func monthlyStatus(_ status: String) -> String {
        switch status {
        case "incomplete": "giving.statusIncomplete"
        case "incomplete_expired": "giving.statusIncompleteExpired"
        case "trialing": "giving.statusTrialing"
        case "active": "giving.statusActive"
        case "past_due": "giving.statusPastDue"
        case "canceled": "giving.statusCanceled"
        case "unpaid": "giving.statusUnpaid"
        case "paused": "giving.statusPaused"
        default: "giving.statusUnknown"
        }
    }

    /// What the end of a monthly gift's period means, with that server time. Nil when there is none to come or the
    /// status says nothing about one.
    static func period(of gift: GiftHistory.Monthly) -> Period? {
        guard let end = gift.currentPeriodEnd,
              !["giving.statusCanceled", "giving.statusIncompleteExpired", "giving.statusUnknown"]
                  .contains(monthlyStatus(gift.status)) else { return nil }
        return gift.cancelAtPeriodEnd ? .ends(end) : .renews(end)
    }

    static func dollars(_ cents: Int, locale: Locale) -> String {
        (Decimal(cents) / 100).formatted(.currency(code: "USD").locale(locale))
    }
}
