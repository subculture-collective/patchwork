import Foundation

/// The member's public record as it is now. A change names `cid`, so it cannot overwrite a version
/// nobody saw.
struct OwnPost: Equatable {
    let uri, cid: String
    let record: AidPostRecord

    var closed: Bool { record.status == "resolved" || record.status == "closed" }
    /// Set when the post shows a county and not a ZIP.
    var countyId: String? { record.location.countyId }
    var area: String { record.location.areaLabel ?? record.location.postalCode ?? "" }

    /// The record as a form, or nil when it holds something this version of the app does not know.
    var draft: PostingDraft? {
        guard let kind = PostKind(rawValue: record.postType ?? "request"),
              let category = AidCategory(rawValue: record.category),
              let urgency = ["low": 2, "medium": 3, "high": 4, "critical": 5][record.urgency] else { return nil }
        return PostingDraft(kind: kind, title: record.title, details: record.description,
                            postalCode: record.location.postalCode ?? "", category: category, urgency: urgency)
    }
}

/// What the server says can happen to a post, and whether its public copy has followed.
struct PostLifecycle: Equatable {
    let status: String
    let next: [String]
    let syncState: String

    func canClose(_ post: OwnPost) -> Bool { !post.closed && status != "resolved" && next.contains("resolved") }

    /// Closed here, but the public record does not say so yet.
    func needsSync(_ post: OwnPost) -> Bool {
        syncState == "pending" || syncState == "failed" || (status == "resolved" && !post.closed)
    }
}

/// Requests about the signed-in member's own posts. They throw `RequestFailure`. Each change takes the
/// key that the server applies once.
struct PostsAPI {
    let api: MemberAPI
    let did: String

    private struct Stored: Decodable {
        let uri, cid: String
        let record: AidPostRecord
    }
    private struct Lifecycle: Decodable {
        let postUri, currentStatus: String
        let validTransitions: [String]
        let publicSyncState: String?
    }
    private struct Publication: Encodable { let uri, expectedCid: String }
    private struct Update: Encodable { let uri, expectedCid: String; let record: AidPostRecord }
    private struct Transition: Encodable { let postUri, targetStatus, now: String }
    private struct Sync: Encodable { let uri, expectedCid, updatedAt: String }

    /// Returns only when the server confirms the post is public.
    func publish(_ post: NormalizedPost, _ attempt: PublishAttempt) async throws {
        let stored: Stored = try await api.send("POST", "/at/aid-posts", body: post.record(at: attempt.at),
                                                idempotencyKey: attempt.key)
        try confirm(stored.uri.hasPrefix("at://\(did)/app.patchwork.aid.post/") && !stored.cid.isEmpty)
    }

    func mine(page: Int) async throws -> PublicationPage {
        try await api.get("/account/requests", query: [URLQueryItem(name: "page", value: String(page))])
    }

    /// One post's line in the list, or nil when the server no longer has it.
    func row(_ uri: String) async throws -> PublicationPage.Request? {
        let page: PublicationPage = try await api.get("/account/requests", query: [URLQueryItem(name: "uri", value: uri)])
        return page.requests.first { $0.uri == uri }
    }

    func read(_ uri: String) async throws -> OwnPost {
        let stored: Stored = try await api.get("/at/aid-posts", query: [URLQueryItem(name: "uri", value: uri)])
        try confirm(stored.uri == uri && !stored.cid.isEmpty)
        return OwnPost(uri: stored.uri, cid: stored.cid, record: stored.record)
    }

    func lifecycle(_ uri: String) async throws -> PostLifecycle {
        let answer: Lifecycle = try await api.get("/aid/post/lifecycle",
                                                  query: [URLQueryItem(name: "postUri", value: uri)])
        try confirm(answer.postUri == uri)
        return PostLifecycle(status: answer.currentStatus, next: answer.validTransitions,
                             syncState: answer.publicSyncState ?? "")
    }

    func update(_ current: OwnPost, to post: NormalizedPost, at time: String, key: String) async throws {
        let body = Update(uri: current.uri, expectedCid: current.cid, record: post.record(at: time, over: current.record))
        let stored: Stored = try await api.send("PUT", "/at/aid-posts", body: body, idempotencyKey: key)
        try confirm(stored.uri == current.uri)
    }

    /// Closes the post in Patchwork. `sync` then closes the public copy, as the web page does.
    func close(_ uri: String, at time: String, key: String) async throws {
        let body = Transition(postUri: uri, targetStatus: "resolved", now: time)
        let _: NoAnswer = try await api.send("POST", "/aid/post/transition", body: body, idempotencyKey: key)
    }

    func sync(_ current: OwnPost, at time: String, key: String) async throws {
        let body = Sync(uri: current.uri, expectedCid: current.cid, updatedAt: time)
        let _: NoAnswer = try await api.send("POST", "/at/aid-posts/status/reconcile", body: body, idempotencyKey: key)
    }

    func delete(_ current: OwnPost, key: String) async throws {
        let body = Publication(uri: current.uri, expectedCid: current.cid)
        let _: NoAnswer = try await api.send("DELETE", "/at/aid-posts", body: body, idempotencyKey: key)
    }

    /// An answer about something else than what was asked proves nothing.
    private func confirm(_ matches: Bool) throws {
        if !matches { throw RequestFailure(code: "INVALID_RESPONSE", status: 200) }
    }
}
