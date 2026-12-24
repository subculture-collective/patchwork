/// One filter the person can see and take off. The words and the area have their own fields.
enum DiscoveryFilter: String, CaseIterable {
    case type, category, service, program, libraries, distance, urgency, age, status, dataset
}

extension DiscoveryQuery {
    /// The same lists the web app offers. These two mirror packages/shared.
    static let services = ["food", "housing", "health", "legal", "clothing", "hygiene", "benefits", "transport",
                           "disability", "employment", "youth", "reentry", "community"]
    static let programs = ["wic", "snap", "tanf", "medicaid", "social-security", "va-benefits", "vet-center",
                           "public-housing", "housing-vouchers", "housing-counseling"]
    static let distanceChoicesKm = [5, 10, 20, 50, 100, 250]
    /// The web app's default.
    static let defaultDistanceKm = 20
    static let ageChoicesHours = [24, 168, 720]

    var activeFilters: [DiscoveryFilter] {
        DiscoveryFilter.allCases.filter {
            switch $0 {
            case .type: kind.postType != nil
            case .category: !category.isEmpty
            case .service: !service.isEmpty
            case .program: !program.isEmpty
            case .libraries: includeLibraries
            case .distance: radiusKm > 0
            case .urgency: urgency > 0
            case .age: maxAgeHours > 0
            case .status: !status.isEmpty
            case .dataset: dataset != .all
            }
        }
    }

    /// The same search without one filter, from its first page.
    func without(_ filter: DiscoveryFilter) -> DiscoveryQuery {
        var query = self
        switch filter {
        case .type: if kind.postType != nil { query.kind = .posts }
        case .category: query.category = ""
        case .service: query.service = ""
        case .program: query.program = ""
        case .libraries: query.includeLibraries = false
        case .distance: query.radiusKm = 0
        case .urgency: query.urgency = 0
        case .age: query.maxAgeHours = 0
        case .status: query.status = ""
        case .dataset: query.dataset = .all
        }
        query.page = 1
        return query
    }

    /// Takes every filter off. As on the web, the reset for resources also empties the words;
    /// the one for requests and offers keeps them.
    func cleared() -> DiscoveryQuery {
        var query = activeFilters.reduce(self) { $0.without($1) }
        if query.kind == .resources { query.search = "" }
        query.page = 1
        return query
    }
}
