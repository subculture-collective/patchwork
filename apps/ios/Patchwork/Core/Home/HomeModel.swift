import Foundation
import Observation

/// What is listed around one area, as the home screen shows it.
struct NearbyListings: Equatable {
    static let placeLimit = 3
    static let requestLimit = 2

    let places: [PublicListing]
    let placeTotal: Int
    /// Nil when only the requests could not be loaded.
    let requests: [PublicListing]?
    /// The older of the two answers.
    let fetchedAt: Date
    /// Why a saved copy is shown. Nil when both answers are fresh.
    let savedBecause: DiscoveryFailure?
}

/// The area the home screen shows and what is listed there. It never asks for the phone's position.
@MainActor @Observable
final class HomeModel {
    /// The web app's preview area, downtown Chicago. A public point, not anyone's position.
    static let previewCenter = GeoPoint(latitude: 41.885, longitude: -87.623)

    enum Phase: Equatable {
        case loading
        case loaded(NearbyListings)
        case failed(DiscoveryFailure)
    }

    /// The chosen ZIP. Empty is the preview area. Memory only.
    private(set) var zip = ""
    private(set) var phase = Phase.loading
    /// The last ZIP that was entered is not one the app knows.
    private(set) var unknownZIP = false
    /// The load in progress, so that tests can wait for it.
    private(set) var loading: Task<Void, Never>?
    /// True only while the server says that it takes no gifts.
    private(set) var givingOff = false
    private(set) var checkingGiving: Task<Void, Never>?

    private let repository: DiscoveryRepository
    private let givingEnabled: () async throws -> Bool

    init(repository: DiscoveryRepository, givingEnabled: @escaping () async throws -> Bool = { true }) {
        self.repository = repository
        self.givingEnabled = givingEnabled
    }

    /// The directory search for places in an area.
    static func places(_ zip: String) -> DiscoveryQuery {
        var query = DiscoveryQuery(.resources)
        query.postalCode = zip
        return query
    }

    /// The directory search for open requests in an area.
    static func requests(_ zip: String) -> DiscoveryQuery {
        var query = DiscoveryQuery(.requests)
        query.postalCode = zip
        return query
    }

    /// Loads the area again, as each time the screen opens.
    func refresh() {
        loading?.cancel()
        phase = .loading
        let zip = zip
        loading = Task {
            let next: Phase
            do { next = .loaded(try await nearby(zip)) }
            catch { next = .failed(error as? DiscoveryFailure ?? .failed) }
            // An answer for an area that has since been replaced is dropped.
            if !Task.isCancelled { phase = next }
        }
        checkingGiving?.cancel()
        checkingGiving = Task {
            // When it cannot be checked, the link to give stays.
            let enabled = (try? await givingEnabled()) ?? true
            if !Task.isCancelled { givingOff = !enabled }
        }
    }

    /// Shows another area. A ZIP the app does not know changes nothing else, and nothing is sent.
    func find(_ typed: String) async {
        let code = typed.trimmingCharacters(in: .whitespacesAndNewlines)
        unknownZIP = !(await repository.knows(postalCode: code))
        guard !unknownZIP else { return }
        zip = code
        refresh()
    }

    /// The field has changed, so what was said about the last entry no longer applies.
    func editZIP() {
        unknownZIP = false
    }

    private func nearby(_ zip: String) async throws -> NearbyListings {
        let center = zip.isEmpty ? Self.previewCenter : nil
        let (repository, forPlaces, forRequests) = (repository, Self.places(zip), Self.requests(zip))
        async let places = repository.load(forPlaces, position: center, isPublicPoint: true)
        async let requests = repository.load(forRequests, position: center, isPublicPoint: true)
        let found = try await places
        // As on the web, the places are still worth showing without the requests.
        let open = try? await requests
        return NearbyListings(
            places: Array(found.page.listings.prefix(NearbyListings.placeLimit)), placeTotal: found.page.total,
            requests: open.map { Array($0.page.listings.prefix(NearbyListings.requestLimit)) },
            fetchedAt: min(found.page.fetchedAt, open?.page.fetchedAt ?? found.page.fetchedAt),
            savedBecause: found.savedBecause ?? open?.savedBecause)
    }
}

/// Where the links on the home screen lead. They are built from the app itself, so they need no request.
enum HomeLinks {
    static let supportAddress = "info@subcult.tv"
    static let support = "mailto:\(supportAddress)"
    static let crisisNumbers = ["911", "988", "211"]

    static func call(_ number: String) -> String { "tel:\(number)" }

    /// A policy page of the web app of the same environment.
    static func legal(_ page: LegalPage, on webOrigin: URL) -> URL {
        webOrigin.appending(path: "legal/\(page.rawValue)")
    }

    enum LegalPage: String, CaseIterable {
        case terms, privacy
        case guidelines = "community-guidelines"
    }
}
