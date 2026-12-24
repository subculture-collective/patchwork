import Foundation

/// The public post that someone answers, from `/query/aid-post`.
struct AidPost: Decodable, Equatable {
    let uri, title, status: String
    let summary, recordOrigin, postType: String?

    var isOffer: Bool { postType == "offer" }
    var closed: PostClosed? { PostClosed.of(origin: recordOrigin ?? "", type: postType ?? "request", status: status) }
}

/// Why a post takes no answer in the app. The server checks everything again and has the last word.
enum PostClosed: Equatable {
    case demo, ended, unknown

    /// Nil when the post can be answered.
    static func of(origin: String, type: String, status: String) -> PostClosed? {
        if origin == "synthetic" { return .demo }
        if type != "request" && type != "offer" { return .unknown }
        return switch status {
        case "open": nil
        // Several people can help with one request, so it may still have room. Only its owner and the server know.
        case "in-progress": type == "offer" ? .ended : nil
        case "resolved", "closed": .ended
        default: .unknown
        }
    }
}

/// An offer to help with a request, or an ask for something offered. Its note is private.
struct Offer: Decodable, Equatable, Identifiable {
    enum Direction: String, Decodable { case received, sent }

    let id, requestUri, postType, status, expiresAt: String
    let direction: Direction
    let note: String?

    var received: Bool { direction == .received }
    var ask: Bool { postType == "offer" }
    var pending: Bool { status == "pending" }
}

/// The accepted connection an offer became. Only then does the server say who the other person is.
struct Agreement: Decodable, Equatable, Identifiable {
    let id, offerId, requestUri, status, requesterDid, helperDid, counterpartDid, acceptedAt: String
    let postType, completedAt: String?
}

/// Places for helpers on one of the member's own requests. One place until the owner sets a number.
struct Pickup: Decodable, Equatable {
    let requestUri: String
    let helperCapacity: Int
    let configured: Bool
    let status: String
    let occupied, active: Int

    var finished: Bool { ["resolved", "archived"].contains(status) }
    /// A status this version of the app does not know allows nothing.
    var open: Bool { ["open", "triaged", "assigned", "in_progress"].contains(status) }
    var full: Bool { configured && occupied >= helperCapacity }
    /// Places that can be set: never fewer than are already taken.
    var places: ClosedRange<Int> { min(max(1, occupied), 20)...20 }
    var canClose: Bool { open && configured && active == 0 }
}

/// Everything the member has to do with offers, from `/coordination/mine`.
struct Coordination: Decodable, Equatable {
    let pickups: [Pickup]
    let offers: [Offer]
    let connections: [Agreement]

    func pickup(_ uri: String) -> Pickup? { pickups.first { $0.requestUri == uri } }
    func agreement(_ offer: Offer) -> Agreement? { connections.first { $0.offerId == offer.id } }

    /// The member's own answer that still stands: waiting, or accepted and going on or done.
    func standing(_ uri: String) -> Offer? {
        offers.first { offer in
            guard offer.requestUri == uri, !offer.received else { return false }
            let arrangement = agreement(offer)?.status
            return offer.pending || offer.status == "accepted" && (arrangement == "active" || arrangement == "completed")
        }
    }

    /// The member's posts to list. Every request that is still open is there, even without offers, because it
    /// has places and suggestions. The ones waiting for an answer come first.
    var ownPosts: [String] {
        let received = offers.filter(\.received)
        var seen: Set<String> = []
        return (received.filter(\.pending).map(\.requestUri) + pickups.filter { !$0.finished }.map(\.requestUri)
            + received.map(\.requestUri)).filter { seen.insert($0).inserted }
    }
}

enum OfferDecision: String {
    case accept, decline, cancel

    /// The status the offer has afterwards.
    var status: String {
        switch self {
        case .accept: "accepted"
        case .decline: "declined"
        case .cancel: "cancelled"
        }
    }
}

/// One reason for a suggestion. The server sends it as an English sentence. The known ones can then be
/// shown in the app's language, and `other` keeps the sentence.
struct SuggestionReason: Equatable {
    enum Kind: Equatable {
        case category, resourceCategory, availability, distance, distanceCounty, distanceUnknown, languages,
             languagesAny, needs, needsAny, verified, notVerified, resourceVerified, other
    }

    let kind: Kind
    var value = ""

    init(kind: Kind, value: String = "") {
        self.kind = kind
        self.value = value
    }

    init(_ sentence: String) {
        let fixed: [(Regex<Substring>, Kind)] = [
            (#/Approximate distance is unavailable\./#, .distanceUnknown),
            (#/No language requirement was specified\./#, .languagesAny),
            (#/No accessibility requirement was specified\./#, .needsAny),
            (#/Volunteer verification is active\./#, .verified),
            (#/Volunteer verification is not active\./#, .notVerified),
            (#/Resource verification and stewardship are active\./#, .resourceVerified),
        ]
        let valued: [(Regex<(Substring, Substring)>, Kind)] = [
            (#/Supports ([a-z-]+)\./#, .category),
            (#/Availability is ([a-z0-9-]+)\./#, .availability),
            (#/Approximate distance is ([0-9]+\.[0-9]) km\./#, .distance),
            (#/Approximate distance is ([0-9]+\.[0-9]) km from the county area\./#, .distanceCounty),
            (#/Matches requested languages: (.+)\./#, .languages),
            (#/Matches accessibility needs: (.+)\./#, .needs),
            (#/Resource category matches ([a-z-]+)\./#, .resourceCategory),
        ]
        if let match = fixed.first(where: { sentence.wholeMatch(of: $0.0) != nil }) {
            self.init(kind: match.1)
            return
        }
        for (pattern, kind) in valued {
            if let match = sentence.wholeMatch(of: pattern) {
                self.init(kind: kind, value: String(match.1))
                return
            }
        }
        self.init(kind: .other, value: sentence)
    }
}

/// A volunteer without a name, or a public listing whose address is `ref`. The server's score is not read.
struct Suggestion: Equatable {
    let ref, kind, label: String
    let reasons: [SuggestionReason]

    var isResource: Bool { kind == "resource" }
}

/// Requests about offers and asks, as the signed-in member. They throw `RequestFailure`. Each change takes
/// the key that the server applies once.
struct OffersAPI {
    let api: MemberAPI
    let did: String

    private struct Answer: Encodable {
        let requestUri: String
        let note: String?

        /// The server wants `note` even when there is none.
        func encode(to encoder: Encoder) throws {
            var values = encoder.container(keyedBy: Keys.self)
            try values.encode(requestUri, forKey: .requestUri)
            try values.encode(note, forKey: .note)
        }

        private enum Keys: CodingKey { case requestUri, note }
    }
    private struct Answered: Decodable { let offer: Offer }
    private struct Decide: Encodable { let offerId, decision: String }
    private struct Decided: Decodable {
        let offer: Offer
        let connection: Agreement?
    }
    private struct PickupChange: Encodable {
        let requestUri, action: String
        var helperCapacity: Int?
    }
    private struct PickupChanged: Decodable { let pickup: Pickup }
    private struct Search: Encodable {
        let requestUri: String
        let requiredLanguages, accessibilityNeeds: [String]
    }
    private struct Found: Decodable {
        struct Policy: Decodable { let opaqueReputationScoreUsed, automaticAssignment: Bool }
        struct Candidate: Decodable {
            let candidateRef, kind, label: String
            let explanations: [String]
        }
        let requestUri: String
        let policy: Policy
        let candidates: [Candidate]
    }

    /// A post's address starts with the account that wrote it.
    func owns(_ uri: String) -> Bool { uri.hasPrefix("at://\(did)/") }

    func mine() async throws -> Coordination {
        try await api.get("/coordination/mine")
    }

    /// Nil when the server has no such post for this member, for example after a block.
    func post(_ uri: String) async throws -> AidPost? {
        struct Posts: Decodable { let results: [AidPost] }
        do {
            let found: Posts = try await api.get("/query/aid-post", query: [URLQueryItem(name: "uri", value: uri)])
            guard let post = found.results.first, post.uri == uri else { throw unexpected }
            return post
        } catch let failure as RequestFailure where failure.status == 404 {
            return nil
        }
    }

    /// Titles of the member's newest posts. The offers themselves only name an address.
    func titles() async throws -> [String: String] {
        let page: PublicationPage = try await api.get("/account/requests", query: [URLQueryItem(name: "page", value: "1")])
        return Dictionary(page.requests.map { ($0.uri, $0.title) }) { $1 }
    }

    func respond(_ uri: String, note: String?, key: String) async throws {
        let answered: Answered = try await api.send("POST", "/coordination/offers",
                                                    body: Answer(requestUri: uri, note: note), idempotencyKey: key)
        try confirm(answered.offer.requestUri == uri && !answered.offer.received && answered.offer.pending)
    }

    func decide(_ id: String, _ decision: OfferDecision, key: String) async throws {
        let decided: Decided = try await api.send("POST", "/coordination/offer-decisions",
                                                  body: Decide(offerId: id, decision: decision.rawValue), idempotencyKey: key)
        try confirm(decided.offer.id == id && decided.offer.status == decision.status
            && (decision != .accept || decided.connection?.offerId == id))
    }

    func setCapacity(_ uri: String, _ places: Int, key: String) async throws {
        try await change(PickupChange(requestUri: uri, action: "set-capacity", helperCapacity: places), key: key)
    }

    func close(_ uri: String, key: String) async throws {
        try await change(PickupChange(requestUri: uri, action: "close"), key: key)
    }

    func suggestions(_ uri: String, languages: [String], needs: [String], key: String) async throws -> [Suggestion] {
        let body = Search(requestUri: uri, requiredLanguages: languages, accessibilityNeeds: needs)
        let found: Found = try await api.send("POST", "/coordination/matches", body: body, idempotencyKey: key)
        // The screen says nobody is scored or assigned, so an answer that says otherwise is not shown.
        try confirm(found.requestUri == uri && !found.policy.opaqueReputationScoreUsed && !found.policy.automaticAssignment)
        return found.candidates.map {
            Suggestion(ref: $0.candidateRef, kind: $0.kind, label: $0.label,
                       reasons: $0.explanations.map { SuggestionReason($0) })
        }
    }

    private func change(_ body: PickupChange, key: String) async throws {
        let changed: PickupChanged = try await api.send("POST", "/coordination/pickups", body: body, idempotencyKey: key)
        try confirm(changed.pickup.requestUri == body.requestUri)
    }

    /// An answer about something else than what was asked proves nothing.
    private var unexpected: RequestFailure { RequestFailure(code: "INVALID_RESPONSE", status: 200) }

    private func confirm(_ matches: Bool) throws {
        if !matches { throw unexpected }
    }
}
