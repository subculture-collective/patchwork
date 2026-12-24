import Foundation
import Observation

/// What the Browse screen shows: the search being edited, the one behind the results, and its pages.
@MainActor @Observable
final class DiscoveryBrowser {
    enum Phase: Equatable {
        case loading
        case loaded(DiscoveryResult)
        case failed(DiscoveryFailure)
    }

    /// The search fields as the person has filled them in.
    var draft = DiscoveryQuery()
    /// The search behind the results, which paging repeats.
    private(set) var applied = DiscoveryQuery()
    private(set) var phase = Phase.loading
    /// The load in progress, so that tests can wait for it.
    private(set) var loading: Task<Void, Never>?

    let repository: DiscoveryRepository

    init(repository: DiscoveryRepository) {
        self.repository = repository
    }

    /// Loads once, when the screen first appears.
    func start() {
        if loading == nil { load(applied) }
    }

    /// Another kind of listing starts a new search.
    func choose(_ kind: DiscoveryKind) {
        guard kind != draft.kind else { return }
        draft = DiscoveryQuery(kind)
        load(draft)
    }

    func search() {
        draft.page = 1
        load(draft)
    }

    func show(page: Int) {
        var query = applied
        query.page = page
        load(query)
    }

    /// A list left on screen for more than a day is no longer shown as it was.
    func refreshIfExpired(now: Date = Date()) {
        guard case .loaded(let result) = phase, !DiscoveryCache.isCurrent(result.page.fetchedAt, at: now) else { return }
        load(applied)
    }

    private func load(_ query: DiscoveryQuery) {
        loading?.cancel()
        applied = query
        phase = .loading
        loading = Task {
            let next: Phase
            do { next = .loaded(try await repository.load(query)) }
            catch { next = .failed(error as? DiscoveryFailure ?? .failed) }
            // An answer to a search that has since been replaced is dropped.
            if !Task.isCancelled { phase = next }
        }
    }
}
