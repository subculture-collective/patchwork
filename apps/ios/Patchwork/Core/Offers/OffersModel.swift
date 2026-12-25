import Foundation
import Observation

/// What one offers screen shows a signed-in member: their offers and asks, or with `uri` one post. It holds
/// private notes, so it lives only as long as that screen, and nothing in it is saved.
@MainActor @Observable
final class OffersModel {
    let uri: String?
    let owner: Bool
    /// Nil until the server has sent it and after it could not be read again. Nothing can be answered or
    /// decided without it.
    private(set) var mine: Coordination?
    private(set) var titles: [String: String] = [:]
    private(set) var post: AidPost?
    /// The server has no such post for this member.
    private(set) var gone = false
    private(set) var busy = false
    /// Catalog keys that say what happened.
    private(set) var loadFailure: String?
    private(set) var notice: String?
    /// The server asked for an active volunteer profile.
    private(set) var needsProfile = false
    private(set) var suggestions: [Suggestion]?
    private(set) var note = ""
    var languages = ""
    var needs = ""
    /// One key for each change until the server has answered for it. The change is in the name, so editing
    /// it makes a new key.
    @ObservationIgnored private var keys: [String: String] = [:]
    private let api: OffersAPI

    init(api: OffersAPI, uri: String? = nil) {
        self.api = api
        self.uri = uri
        owner = uri.map(api.owns) ?? false
    }

    /// The server counts UTF-16 units.
    func edit(note: String) {
        self.note = note.limited(to: 1000)
    }

    func reload() async {
        guard begin() else { return }
        defer { busy = false }
        await read()
    }

    func respond() async {
        guard !owner, !busy, let post, post.closed == nil, let mine, mine.standing(post.uri) == nil else { return }
        let text = note.trimmingCharacters(in: .whitespacesAndNewlines)
        let sent = text.isEmpty ? nil : text
        await change("respond:\(post.uri):\(text)", done: post.isOffer ? "offers.askSent" : "offers.sent",
                     landed: { $0.standing(post.uri) != nil }) {
            try await api.respond(post.uri, note: sent, key: $0)
        }
        if self.mine?.standing(post.uri) != nil { note = "" }
    }

    func decide(_ offer: Offer, _ decision: OfferDecision) async {
        guard mine?.offers.contains(where: { $0.id == offer.id && $0.pending }) == true else { return }
        let done = switch decision {
        case .accept: "offers.accepted"
        case .decline: "offers.declined"
        case .cancel: "offers.withdrawn"
        }
        await change("\(decision.rawValue):\(offer.id)", done: done, landed: { mine in
            mine.offers.contains { $0.id == offer.id && $0.status == decision.status }
        }) {
            try await api.decide(offer.id, decision, key: $0)
        }
    }

    func setCapacity(_ places: Int) async {
        guard let uri, let pickup = mine?.pickup(uri), pickup.open, pickup.places.contains(places) else { return }
        await change("pickup:\(uri):\(places)", done: "offers.placesSaved", landed: { mine in
            mine.pickup(uri).map { $0.configured && $0.helperCapacity == places } == true
        }) {
            try await api.setCapacity(uri, places, key: $0)
        }
    }

    func closePickup() async {
        guard let uri, mine?.pickup(uri)?.canClose == true else { return }
        await change("close:\(uri)", done: "offers.pickupClosed", landed: { $0.pickup(uri)?.finished == true }) {
            try await api.close(uri, key: $0)
        }
    }

    func suggest() async {
        guard !busy, let uri, mine?.pickup(uri)?.open == true else { return }
        let languages = Self.words(self.languages), needs = Self.words(self.needs)
        suggestions = nil
        guard languages.count <= 10, languages.allSatisfy({ 2...16 ~= $0.utf16.count }),
              needs.count <= 10, needs.allSatisfy({ $0.utf16.count <= 80 }) else {
            notice = "offers.searchInvalid"
            return
        }
        guard begin() else { return }
        defer { busy = false }
        var found: [Suggestion]?
        let failure = await send("suggest:\(uri):\(languages):\(needs)") {
            found = try await api.suggestions(uri, languages: languages, needs: needs, key: $0)
        }
        guard let failure else {
            suggestions = found
            return
        }
        if failure.changedNothing {
            await read()
            notice = Self.refusal(failure.code)
        } else {
            notice = Self.failure(failure.code)
        }
    }

    /// One thing runs at a time.
    private func begin() -> Bool {
        guard !busy else { return false }
        busy = true
        notice = nil
        return true
    }

    /// Makes a change, reads everything again and says what happened. `landed` checks what the server sends,
    /// because an answer can get lost on the way, and a repeated key can bring back one that is no longer true.
    private func change(_ name: String, done: String, landed: (Coordination) -> Bool,
                        _ request: (String) async throws -> Void) async {
        guard begin() else { return }
        defer { busy = false }
        needsProfile = false
        let failure = await send(name, request)
        await read()
        needsProfile = failure?.code == "ACTIVE_VOLUNTEER_PROFILE_REQUIRED"
        if let failure, failure.changedNothing {
            notice = Self.refusal(failure.code)
        } else if let mine {
            if landed(mine) {
                keys[name] = nil
                notice = done
            } else {
                notice = failure == nil ? "offers.changed" : "offers.unconfirmed"
            }
        } else {
            notice = failure == nil ? done : "offers.unconfirmed"
        }
    }

    /// Nil when the server confirmed the change. The key is kept while the server has not answered for it.
    private func send(_ name: String, _ request: (String) async throws -> Void) async -> RequestFailure? {
        let key = keys[name] ?? UUID().uuidString
        keys[name] = key
        do {
            try await request(key)
            keys[name] = nil
            return nil
        } catch {
            let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
            if failure.changedNothing { keys[name] = nil }
            return failure
        }
    }

    private func read() async {
        do {
            let mine = try await api.mine()
            var post: AidPost?
            if let uri {
                post = try await api.post(uri)
            } else if let found = try? await api.titles() {
                // Titles only make the list easier to read, so it does not wait on them being there.
                titles = found
            }
            self.mine = mine
            self.post = post
            gone = uri != nil && post == nil
            suggestions = nil
            loadFailure = nil
        } catch is CancellationError {
            // The screen closed.
        } catch {
            // What was shown may be out of date, so nothing on it can be decided until it loads again.
            mine = nil
            post = nil
            gone = false
            suggestions = nil
            let refused = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
            loadFailure = Self.failure(refused.code)
        }
    }

    private static func words(_ text: String) -> [String] {
        text.split(separator: ",").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
    }

    /// Why the server said no. Nothing was changed. No sentence says who blocked whom.
    static func refusal(_ code: String) -> String {
        switch code {
        case "SELF_OFFER_FORBIDDEN", "SELF_ASK_FORBIDDEN": "offers.refusedOwn"
        case "DEMO_COORDINATION_FORBIDDEN": "offers.refusedDemo"
        case "REQUEST_NOT_AVAILABLE", "MATCH_REQUEST_CLOSED": "offers.refusedClosed"
        case "REQUEST_NOT_FOUND": "offers.gone"
        case "PARTICIPANT_DEACTIVATED": "offers.refusedDeactivated"
        case "PARTICIPANTS_BLOCKED": "offers.refusedBlocked"
        case "COORDINATION_QUARANTINED": "offers.refusedModeration"
        case "ACTIVE_VOLUNTEER_PROFILE_REQUIRED": "offers.refusedProfile"
        case "OFFER_ALREADY_OPEN": "offers.refusedAlready"
        case "OFFER_NOT_PENDING", "OFFER_NOT_FOUND": "offers.refusedStale"
        case "OFFER_EXPIRED": "offers.refusedExpired"
        case "PICKUP_FULL": "offers.refusedFull"
        case "HELPER_ALREADY_COMMITTED": "offers.refusedCommitted"
        case "CAPACITY_BELOW_COMMITMENTS": "offers.refusedCapacity"
        case "PICKUP_HAS_ACTIVE_HELPERS": "offers.refusedActive"
        case "LEGACY_ARRANGEMENT_ACTIVE": "offers.refusedLegacy"
        case "PICKUP_NOT_CONFIGURED": "offers.refusedUnconfigured"
        case "MATCH_REQUEST_NOT_DISCOVERABLE": "offers.refusedUndiscoverable"
        case "OFFER_CANCEL_FORBIDDEN", "OFFER_DECISION_FORBIDDEN", "PICKUP_FORBIDDEN", "MATCH_REQUEST_FORBIDDEN",
             "PICKUP_NOT_FOR_OFFERS", "MATCH_NOT_FOR_OFFERS", "FORBIDDEN": "offers.refusedForbidden"
        default: failure(code)
        }
    }

    /// Why something could not be read or confirmed.
    static func failure(_ code: String) -> String {
        switch code {
        case "OFFLINE": "member.offline"
        case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
        case "CURRENT_POLICY_CONSENT_REQUIRED": "member.consentRequired"
        case "ACCOUNT_DEACTIVATED": "auth.deactivated"
        case "SESSION_EXPIRED": "auth.expired"
        default: "member.failed"
        }
    }
}
