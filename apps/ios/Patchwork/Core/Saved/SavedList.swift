import Foundation
import Observation

/// Why saving, or a change to what is saved, did not work, as a catalog key.
func savedFailureKey(_ error: Error) -> String {
    if let refusal = error as? SaveRefusal {
        return refusal == .textTooLong ? "saved.textTooLong" : "saved.invalid"
    }
    return switch (error as? RequestFailure)?.code ?? "" {
    case "SAVED_LIMIT": "saved.limit"
    case "RESOURCE_NOT_FOUND": "saved.resourceGone"
    case "SAVED_ITEM_NOT_FOUND": "saved.itemGone"
    case "INVALID_POSTAL_CODE": "saved.invalidZip"
    case "INVALID_SAVED_DISCOVERY": "saved.invalid"
    case "OFFLINE": "member.offline"
    case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
    default: "member.failed"
    }
}

/// One Save button. A retry repeats its key.
@MainActor @Observable
final class SaveControl {
    private(set) var busy = false
    private(set) var saved = false
    private(set) var message: String?
    @ObservationIgnored private var key = UUID().uuidString.lowercased()
    /// What the last press started, so that tests can wait for it.
    @ObservationIgnored private(set) var working: Task<Void, Never>?

    func save(_ input: @escaping @MainActor () async throws -> SaveInput, with api: SavedAPI) {
        guard !busy, !saved else { return }
        busy = true
        message = nil
        working = Task {
            do {
                try await api.save(try await input(), key: key)
                saved = true
                message = "saved.confirmed"
            } catch is CancellationError {
                // The screen closed.
            } catch {
                // After a refusal the next try is a new one. After no answer it is the same one.
                if (error as? RequestFailure)?.changedNothing == true { key = UUID().uuidString.lowercased() }
                message = savedFailureKey(error)
            }
            busy = false
        }
    }
}

/// The member's saved resources and searches. Every change is read back from the server before the
/// screen shows it. Nothing is kept on the phone.
@MainActor @Observable
final class SavedList {
    struct Row: Identifiable, Equatable {
        let item: SavedItem
        /// Nil for a resource, or a search this app cannot open.
        var search: OpenedSearch?
        var id: String { item.id }
    }

    /// Nil until the server has answered, and again when what it holds now could not be read.
    private(set) var rows: [Row]?
    private(set) var busy = false
    private(set) var loadFailure: String?
    private(set) var notice: String?

    private let api: SavedAPI
    private let geography: @Sendable () async -> PublicGeography?
    /// One key for each change until the server answers it.
    @ObservationIgnored private var keys: [String: String] = [:]
    /// What the last press started, so that tests can wait for it.
    @ObservationIgnored private(set) var working: Task<Void, Never>?

    init(api: SavedAPI, geography: @escaping @Sendable () async -> PublicGeography?) {
        self.api = api
        self.geography = geography
    }

    func reload() {
        work { await $0.refresh() }
    }

    func setAlerts(_ id: String, _ enabled: Bool) {
        change("alerts:\(id):\(enabled)") { try await $0.setAlerts(id, enabled, key: $1) }
    }

    func remove(_ id: String) {
        change("remove:\(id)") { try await $0.remove(id, key: $1) }
    }

    private func change(_ name: String, _ request: @escaping (SavedAPI, String) async throws -> Void) {
        work { list in
            let key = list.keys[name] ?? UUID().uuidString.lowercased()
            list.keys[name] = key
            do {
                try await request(list.api, key)
                list.keys[name] = nil
            } catch {
                if (error as? RequestFailure)?.changedNothing == true { list.keys[name] = nil }
                list.notice = savedFailureKey(error)
            }
            await list.refresh()
        }
    }

    /// Runs one thing at a time.
    private func work(_ step: @escaping @MainActor (SavedList) async -> Void) {
        guard !busy else { return }
        busy = true
        notice = nil
        working = Task {
            await step(self)
            busy = false
        }
    }

    private func refresh() async {
        loadFailure = nil
        do {
            let items = try await api.list()
            let places = items.contains(where: { $0.search != nil }) ? await geography() : nil
            rows = items.map { Row(item: $0, search: $0.search?.opened(places)) }
        } catch {
            // What was shown may no longer be true.
            rows = nil
            loadFailure = savedFailureKey(error)
        }
    }
}
