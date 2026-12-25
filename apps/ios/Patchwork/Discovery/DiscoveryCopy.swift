import SwiftUI

/// Catalog keys for the values the server sends. A value the app does not know is named as
/// unavailable, never shown as a known one.
enum DiscoveryCopy {
    static func kind(_ kind: DiscoveryKind) -> LocalizedStringKey { LocalizedStringKey(kindKey(kind)) }

    static func kindKey(_ kind: DiscoveryKind) -> String {
        switch kind {
        case .requests: "discovery.requests"
        case .offers: "discovery.offers"
        case .posts: "discovery.posts"
        case .resources: "discovery.resources"
        case .volunteers: "discovery.volunteers"
        case .organizations: "discovery.organizations"
        }
    }

    static func mapLevel(_ level: MapLevel) -> String {
        switch level {
        case .states: "map.states"
        case .counties: "map.counties"
        case .zips: "map.zips"
        }
    }

    /// Whose areas the list beside the map shows.
    @MainActor static func mapHeading(_ map: RequestMapModel, _ locale: Locale) -> String {
        let words: String.LocalizationValue
        switch (map.level, map.focus) {
        case (.states, _): words = "map.byState"
        case (.counties, nil): words = "map.byCounty"
        // A county's label ends with its state.
        case (.counties, let focus?): words = "map.countiesIn \(focus.label.components(separatedBy: ", ").last ?? "")"
        case (.zips, nil): words = "map.byZip"
        case (.zips, let focus?): words = "map.zipsIn \(focus.label)"
        }
        return String(localized: LocalizedStringResource(words, locale: locale))
    }

    static func mapCount(_ area: MapArea, _ kind: DiscoveryKind, _ locale: Locale) -> String {
        let words: String.LocalizationValue
        switch kind {
        case .requests: words = "map.requests \(area.count) \(area.label)"
        case .offers: words = "map.offers \(area.count) \(area.label)"
        default: words = "map.posts \(area.count) \(area.label)"
        }
        return String(localized: LocalizedStringResource(words, locale: locale))
    }

    /// What VoiceOver says for the map: the level on screen and the places with the most in it.
    static func mapDescription(_ level: MapLevel, _ areas: [MapArea], _ kind: DiscoveryKind, _ locale: Locale) -> String {
        let name = String(localized: LocalizedStringResource(String.LocalizationValue(mapLevel(level)), locale: locale))
        let most = areas.prefix(3).map { mapCount($0, kind, locale) }.joined(separator: "; ")
        let words: String.LocalizationValue = areas.isEmpty ? "map.descriptionEmpty \(name)" : "map.description \(name) \(most)"
        return String(localized: LocalizedStringResource(words, locale: locale))
    }

    /// What VoiceOver announces for the map of places: how many are in view, or at the opened address.
    @MainActor static func placesHeading(_ map: PlaceMapModel, _ locale: Locale) -> String? {
        if let address = map.address {
            return String(localized: LocalizedStringResource("places.atAddress \(address.count)", locale: locale))
        }
        return map.found.map { mapped($0, locale) }
    }

    static func placesDescription(_ found: PlaceMap?, _ locale: Locale) -> String {
        let count = found.map { mapped($0, locale) } ?? ""
        return String(localized: LocalizedStringResource("places.description \(count)", locale: locale))
    }

    private static func mapped(_ found: PlaceMap, _ locale: Locale) -> String {
        String(localized: LocalizedStringResource("places.mapped \(found.mapped)", locale: locale))
    }

    static func dataset(_ dataset: DiscoveryDataset) -> LocalizedStringKey {
        switch dataset {
        case .all: "discovery.allData"
        case .community: "discovery.community"
        case .demo: "discovery.demoOnly"
        }
    }

    static func postType(_ value: String) -> LocalizedStringKey {
        switch value {
        case "request": "discovery.typeRequest"
        case "offer": "discovery.typeOffer"
        default: "discovery.typeUnknown"
        }
    }

    static func provenance(_ origin: String) -> LocalizedStringKey {
        switch origin {
        case "synthetic": "discovery.demo"
        case "sourced-public": "discovery.sourced"
        case "visitor-created", "member-created": "discovery.member"
        default: "discovery.originUnknown"
        }
    }

    static func failure(_ failure: DiscoveryFailure) -> LocalizedStringKey {
        switch failure {
        case .invalidQuery: "discovery.invalidQuery"
        case .maintenance: "discovery.maintenance"
        case .notFound, .failed: "discovery.failed"
        }
    }

    static func category(_ value: String) -> String {
        switch value {
        case "food": "category.food"
        case "shelter": "category.shelter"
        case "medical": "category.medical"
        case "transport": "category.transport"
        case "childcare": "category.childcare"
        case "other": "category.other"
        case "food-bank": "category.foodBank"
        case "clinic": "category.clinic"
        case "legal-aid": "category.legalAid"
        case "hotline": "category.hotline"
        case "library": "category.library"
        default: "category.unknown"
        }
    }

    static func status(_ value: String) -> String {
        switch value {
        case "open": "status.open"
        case "in-progress": "status.inProgress"
        case "resolved": "status.resolved"
        case "closed": "status.closed"
        case "unverified": "status.unverified"
        case "community-verified": "status.communityVerified"
        case "partner-verified": "status.partnerVerified"
        case "immediate": "status.immediate"
        case "within-24h": "status.withinDay"
        case "scheduled": "status.scheduled"
        case "unavailable": "status.unavailable"
        default: "status.unknown"
        }
    }

    static func service(_ value: String) -> String {
        switch value {
        case "food": "filters.service.food"
        case "housing": "filters.service.housing"
        case "health": "filters.service.health"
        case "legal": "filters.service.legal"
        case "clothing": "filters.service.clothing"
        case "hygiene": "filters.service.hygiene"
        case "benefits": "filters.service.benefits"
        case "transport": "filters.service.transport"
        case "disability": "filters.service.disability"
        case "employment": "filters.service.employment"
        case "youth": "filters.service.youth"
        case "reentry": "filters.service.reentry"
        default: "filters.service.community"
        }
    }

    static func program(_ value: String) -> String {
        switch value {
        case "wic": "filters.program.wic"
        case "snap": "filters.program.snap"
        case "tanf": "filters.program.tanf"
        case "medicaid": "filters.program.medicaid"
        case "social-security": "filters.program.socialSecurity"
        case "va-benefits": "filters.program.vaBenefits"
        case "vet-center": "filters.program.vetCenter"
        case "public-housing": "filters.program.publicHousing"
        case "housing-vouchers": "filters.program.housingVouchers"
        default: "filters.program.housingCounseling"
        }
    }

    static func age(_ hours: Int) -> LocalizedStringKey {
        switch hours {
        case 24: "filters.ageDay"
        case 168: "filters.ageWeek"
        case 720: "filters.ageMonth"
        default: "filters.ageAny"
        }
    }

    static func problem(_ problem: LocationProblem) -> String {
        switch problem {
        case .denied: "filters.denied"
        case .restricted: "filters.restricted"
        case .off: "filters.off"
        case .unavailable: "filters.unavailable"
        case .timedOut: "filters.timedOut"
        }
    }

    /// The web app shows miles in both languages.
    static func miles(_ kilometers: Double, _ locale: Locale) -> String {
        let miles = kilometers / 1.609344
        return miles.formatted(.number.precision(.fractionLength(0...(miles < 10 ? 1 : 0))).locale(locale))
    }

    /// A time in the chosen language, or words saying there is none.
    static func time(_ date: Date?, _ locale: Locale) -> Text {
        guard let date else { return Text("discovery.timeUnknown") }
        return Text(verbatim: date.formatted(Date.FormatStyle(date: .abbreviated, time: .shortened).locale(locale)))
    }

    static func time(_ serverTime: String, _ locale: Locale) -> Text {
        time(PublicTime.date(serverTime), locale)
    }
}
