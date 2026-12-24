import SwiftUI

/// Catalog keys for the values the server sends. A value the app does not know is named as
/// unavailable, never shown as a known one.
enum DiscoveryCopy {
    static func kind(_ kind: DiscoveryKind) -> LocalizedStringKey {
        switch kind {
        case .requests: "discovery.requests"
        case .offers: "discovery.offers"
        case .resources: "discovery.resources"
        case .volunteers: "discovery.volunteers"
        case .organizations: "discovery.organizations"
        }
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

    /// A time in the chosen language, or words saying there is none.
    static func time(_ date: Date?, _ locale: Locale) -> Text {
        guard let date else { return Text("discovery.timeUnknown") }
        return Text(verbatim: date.formatted(Date.FormatStyle(date: .abbreviated, time: .shortened).locale(locale)))
    }

    static func time(_ serverTime: String, _ locale: Locale) -> Text {
        time(PublicTime.date(serverTime), locale)
    }
}
