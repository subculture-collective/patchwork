import Foundation
import Observation

/// The member's own requests and offers. Every change is read back from the server before the screen
/// shows it.
@MainActor @Observable
final class MyPosts {
    /// `post` and `lifecycle` are missing until the server has sent both; nothing can be changed without them.
    struct Open {
        var row: PublicationPage.Request
        var post: OwnPost?
        var lifecycle: PostLifecycle?

        /// The server takes new files only for a post that is still open.
        var canAddFiles: Bool {
            guard let post, let lifecycle else { return false }
            return !post.closed && !["resolved", "archived"].contains(lifecycle.status)
        }
    }

    /// Unsaved changes to a public post. They are only in memory.
    struct Edit {
        var draft: PostingDraft
        var area: PostalArea?
        var issues: [PostingIssue] = []
        var refusal: PostRefusal?
    }

    enum Notice: Equatable {
        case saved, closed, deleted, gone
        /// The server gave no answer, so the change may or may not have gone through.
        case unconfirmed
        case changedElsewhere, cannotClose, activeHelpers, forbidden, publicPending
        /// Anything else that changed nothing, with the server's code.
        case failed(String)
    }

    private(set) var list: PublicationPage?
    private(set) var open: Open?
    private(set) var edit: Edit?
    private(set) var busy = false
    /// The server's code, when what should be on the screen could not be read.
    private(set) var loadFailure: String?
    private(set) var notice: Notice?

    private let posts: PostsAPI
    private let geography: @Sendable () throws -> PublicGeography
    @ObservationIgnored private var places: PublicGeography?
    @ObservationIgnored private var page = 1
    /// The server applies a key once and only for the same body, so a retry repeats the key and the time.
    @ObservationIgnored private var commands: [String: (key: String, at: String)] = [:]
    /// What the last press started, so that tests can wait for it.
    @ObservationIgnored private(set) var working: Task<Void, Never>?

    init(posts: PostsAPI, geography: @escaping @Sendable () throws -> PublicGeography) {
        self.posts = posts
        self.geography = geography
    }

    func reload() {
        work { await $0.refresh() }
    }

    func show(page number: Int) {
        guard !busy else { return }
        page = number
        reload()
    }

    /// Opens one post, or goes back to the list with nil.
    func show(_ row: PublicationPage.Request?) {
        guard !busy else { return }
        open = row.map { Open(row: $0) }
        edit = nil
        loadFailure = nil
        reload()
    }

    func startEdit() {
        guard let post = open?.post, !post.closed, let draft = post.draft else { return }
        work { model in
            if model.places == nil {
                let read = model.geography
                model.places = await Task.detached { try? read() }.value
            }
            model.edit = Edit(draft: draft, area: model.places?.postalArea(draft.postalCode))
        }
    }

    func change(_ draft: PostingDraft) {
        guard !busy, let edit else { return }
        var next = draft.limited
        if next.postalCode != edit.draft.postalCode { next.countyInstead = false }
        guard next != edit.draft else { return }
        self.edit = Edit(draft: next, area: places?.postalArea(next.postalCode))
    }

    /// Reads the post again: an earlier try to save may have gone through.
    func cancelEdit() {
        guard !busy else { return }
        edit = nil
        reload()
    }

    func saveEdit() {
        guard !busy, let post = open?.post, let edit else { return }
        var draft = edit.draft, area = edit.area
        // A post that shows a county has no ZIP to fill in. Leaving the ZIP empty keeps that county.
        if let county = post.countyId, draft.postalCode.isEmpty {
            draft.countyInstead = true
            area = PostalArea(countyId: county, county: "", state: "", isSmall: true)
        }
        let missing = draft.issues(area: area, zone: .gmt)
        self.edit?.issues = missing
        self.edit?.refusal = nil
        guard missing.isEmpty, let changed = draft.post(in: area) else { return }
        work { model in
            let failure = await model.send("edit:\(post.uri):\(post.cid):\(changed.digest)") {
                try await $0.update(post, to: changed, at: $1.at, key: $1.key)
            }
            guard let failure else {
                model.edit = nil
                model.notice = .saved
                return await model.refresh()
            }
            // The form stays, so pressing save again repeats the same change.
            if !failure.changedNothing {
                model.notice = .unconfirmed
            } else if failure.status == 422 || ["SUBMISSION_SAFETY_UNAVAILABLE", "POSTAL_CODE_REQUIRED",
                                                 "INVALID_COMMAND", "INVALID_RECORD",
                                                 "MAINTENANCE_MODE_ACTIVE"].contains(failure.code) {
                model.edit?.refusal = failure.postRefusal
            } else {
                model.edit = nil
                model.notice = Self.notice(for: failure.code)
                await model.refresh()
            }
        }
    }

    /// Ask the person before calling this: a resolved post cannot be reopened.
    func close() {
        guard let post = open?.post, open?.lifecycle?.canClose(post) == true else { return }
        work { model in
            let failure = await model.send("close:\(post.uri)") { try await $0.close(post.uri, at: $1.at, key: $1.key) }
            if let failure { model.failed(failure) } else { await model.updatePublicCopy(post, then: .closed) }
            await model.refresh()
        }
    }

    func sync() {
        guard let post = open?.post, open?.lifecycle?.needsSync(post) == true else { return }
        work { model in
            await model.updatePublicCopy(post, then: .saved)
            await model.refresh()
        }
    }

    /// Ask the person before calling this.
    func delete() {
        guard let post = open?.post else { return }
        work { model in
            let failure = await model.send("delete:\(post.uri):\(post.cid)") { try await $0.delete(post, key: $1.key) }
            if let failure {
                model.failed(failure)
            } else {
                model.open = nil
                model.edit = nil
                model.notice = .deleted
            }
            await model.refresh()
        }
    }

    private func updatePublicCopy(_ post: OwnPost, then done: Notice) async {
        let failure = await send("sync:\(post.uri):\(post.cid)") { try await $0.sync(post, at: $1.at, key: $1.key) }
        notice = switch failure?.code {
        case nil: done
        case "REVISION_CONFLICT"?: .changedElsewhere
        default: .publicPending
        }
    }

    private func failed(_ failure: RequestFailure) {
        notice = failure.changedNothing ? Self.notice(for: failure.code) : .unconfirmed
    }

    private static func notice(for code: String) -> Notice {
        switch code {
        case "REVISION_CONFLICT", "NOT_FOUND": .changedElsewhere
        case "TRANSITION_NOT_ALLOWED", "ROLE_NOT_PERMITTED": .cannotClose
        case "PICKUP_HAS_ACTIVE_HELPERS": .activeHelpers
        case "UNAUTHORIZED", "FORBIDDEN", "PICKUP_FORBIDDEN": .forbidden
        default: .failed(code)
        }
    }

    /// Nil when the server confirmed the change. The key is forgotten once the server has answered for it.
    private func send(_ name: String, _ request: (PostsAPI, (key: String, at: String)) async throws -> Void) async
        -> RequestFailure? {
        let command = commands[name] ?? (key: UUID().uuidString.lowercased(), at: ServerTime.now())
        commands[name] = command
        do {
            try await request(posts, command)
            commands[name] = nil
            return nil
        } catch {
            let failure = error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
            if failure.changedNothing { commands[name] = nil }
            return failure
        }
    }

    /// Runs one thing at a time.
    private func work(_ step: @escaping @MainActor (MyPosts) async -> Void) {
        guard !busy else { return }
        busy = true
        notice = nil
        working = Task {
            await step(self)
            busy = false
        }
    }

    private func refresh() async {
        do {
            if let shown = open {
                if let row = try await posts.row(shown.row.uri) {
                    open = Open(row: row)
                    let post = try await posts.read(row.uri)
                    let lifecycle = try await posts.lifecycle(row.uri)
                    open = Open(row: row, post: post, lifecycle: lifecycle)
                } else {
                    open = nil
                    edit = nil
                    notice = .gone
                    // The list from before still names it.
                    list = nil
                    list = try await posts.mine(page: page)
                }
            } else {
                list = try await posts.mine(page: page)
            }
            loadFailure = nil
        } catch {
            // What is shown may be out of date, so nothing on it can be changed until it loads again.
            open?.post = nil
            open?.lifecycle = nil
            edit = nil
            loadFailure = (error as? RequestFailure)?.code ?? "REQUEST_FAILED"
        }
    }
}
