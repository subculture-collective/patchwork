import Foundation
import Observation

/// The member's private files for one purpose: one of their posts, or their verification evidence.
/// Everything is in memory and goes when the screen does.
@MainActor @Observable
final class PrivateFiles {
    enum Step: Equatable {
        case chosen, sending
        /// The server gave no answer, so it may have the file.
        case unconfirmed
        /// The server refused this file. It cannot be sent again.
        case rejected
    }

    struct Choice {
        let file: PickedFile
        var step = Step.chosen
        /// The server's code, when the last try failed.
        var problem: String?
        /// Kept, so that a retry sends the same file under the same entry.
        var grant: UploadGrant?
        /// Sent with every request for permission to send this choice.
        let key = UUID().uuidString.lowercased()
    }

    /// A file that was opened.
    struct Shown: Identifiable {
        let id, name: String
        let content: Data
    }

    enum Notice: Equatable {
        case uploaded, deleted, deleteFailed, deleteUnconfirmed, cannotShow
        case problem(FileProblem)
        case failed(String)
    }

    private static let refusals: Set = ["ATTACHMENT_CONTENT_MISMATCH", "INVALID_ATTACHMENT_UPLOAD",
                                        "ATTACHMENT_SIZE_INVALID", "ATTACHMENT_TOO_LARGE", "ATTACHMENT_LENGTH_MISMATCH"]

    let purpose: FilePurpose
    let canAdd: Bool
    /// Nil until the server has sent it.
    private(set) var list: [Attachment]?
    private(set) var choice: Choice?
    var shown: Shown?
    private(set) var busy = false
    private(set) var reading = false
    private(set) var loadFailure: String?
    private(set) var notice: Notice?

    private let api: AttachmentsAPI
    private let now: () -> Date
    @ObservationIgnored private var deletions: [String: String] = [:]
    /// What the last press started, so that tests can wait for it.
    @ObservationIgnored private(set) var working: Task<Void, Never>?

    init(api: AttachmentsAPI, purpose: FilePurpose, canAdd: Bool = true, now: @escaping () -> Date = { Date() }) {
        self.api = api
        self.purpose = purpose
        self.canAdd = canAdd
        self.now = now
    }

    func state(of file: Attachment) -> Attachment.State { file.state(at: now()) }

    var isFull: Bool {
        guard let limit = purpose.limit else { return false }
        return (list ?? []).filter { state(of: $0).uploaded }.count >= limit
    }

    var canChoose: Bool { canAdd && list != nil && !isFull && choice == nil && !busy }

    func reload() {
        work { await $0.refresh() }
    }

    /// `load` reads and checks the file, away from the screen's thread.
    func choose(_ load: @escaping @Sendable () async throws -> PickedFile) {
        guard canChoose else { return }
        reading = true
        work { model in
            do {
                model.choice = Choice(file: try await Task.detached { try await load() }.value)
            } catch {
                model.notice = .problem(error as? FileProblem ?? .unreadable)
            }
            model.reading = false
        }
    }

    /// Sends the choice. After a try without an answer, the server is first asked whether it has the file.
    func send() {
        guard !busy, let chosen = choice, chosen.step != .rejected else { return }
        choice?.step = .sending
        choice?.problem = nil
        work { model in
            do {
                var grant = chosen.grant
                if let grant, try await model.arrived(grant) { return await model.sent() }
                if grant == nil {
                    grant = try await model.api.authorize(chosen.file, for: model.purpose, key: chosen.key)
                    model.choice?.grant = grant
                }
                if let grant { try await model.api.upload(chosen.file, grant) }
                await model.sent()
            } catch {
                await model.settle(Self.failure(error))
            }
        }
    }

    /// Forgets the choice. The server may still list an upload that never finished.
    func drop() {
        guard !busy, let choice else { return }
        self.choice = nil
        notice = nil
        if choice.grant != nil { reload() }
    }

    func open(_ file: Attachment) {
        guard state(of: file) == .ready else { return }
        work { model in
            do {
                let content = try await model.api.read(file.id)
                if FileKind(content: content) == nil {
                    model.notice = .cannotShow
                } else {
                    model.shown = Shown(id: file.id, name: file.filename, content: content)
                }
            } catch {
                model.notice = .failed(Self.failure(error).code)
                await model.refresh()
            }
        }
    }

    /// Ask the person before calling this.
    func delete(_ file: Attachment) {
        work { model in
            let key = model.deletions[file.id] ?? UUID().uuidString.lowercased()
            model.deletions[file.id] = key
            var failure: RequestFailure?
            do { try await model.api.delete(file.id, key: key) } catch { failure = Self.failure(error) }
            await model.refresh()
            let gone = model.list.map { list in !list.contains { $0.id == file.id } } == true
            guard let failure, !gone else {
                model.deletions[file.id] = nil
                model.notice = .deleted
                return
            }
            model.notice = if 400..<500 ~= failure.status {
                .failed(failure.code)
            } else if model.list == nil {
                .deleteUnconfirmed
            } else {
                .deleteFailed
            }
        }
    }

    private func arrived(_ grant: UploadGrant) async throws -> Bool {
        try await api.list(for: purpose).contains { $0.id == grant.attachment.id && state(of: $0).uploaded }
    }

    private func sent() async {
        choice = nil
        notice = .uploaded
        await refresh()
    }

    private func settle(_ failure: RequestFailure) async {
        choice?.problem = failure.code
        if Self.refusals.contains(failure.code) || failure.status == 413 {
            choice?.grant = nil
            choice?.step = .rejected
            return
        }
        guard let grant = choice?.grant else {
            choice?.step = .chosen
            return
        }
        do {
            if try await arrived(grant) { return await sent() }
        } catch {
            choice?.step = .unconfirmed
            return
        }
        if failure.code == "ATTACHMENT_UPLOAD_EXPIRED" { choice?.grant = nil }
        // Read first: the choice cannot be read while its step is being set.
        let again = choice?.grant == nil || 400..<500 ~= failure.status
        choice?.step = again ? .chosen : .unconfirmed
    }

    private static func failure(_ error: Error) -> RequestFailure {
        error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
    }

    private func refresh() async {
        do {
            list = try await api.list(for: purpose)
            loadFailure = nil
        } catch {
            list = nil
            loadFailure = Self.failure(error).code
        }
    }

    /// Runs one thing at a time.
    private func work(_ step: @escaping @MainActor (PrivateFiles) async -> Void) {
        guard !busy else { return }
        busy = true
        notice = nil
        working = Task {
            await step(self)
            busy = false
        }
    }
}
