import SwiftUI

/// The words for offers. A value this version of the app does not know says so and is never shown as
/// another one.
enum OffersCopy {
    static func status(_ offer: Offer, _ agreement: Agreement?) -> LocalizedStringKey {
        if offer.status == "accepted", let agreement {
            return switch agreement.status {
            case "active": "offers.arrangementActive"
            case "completed": "offers.arrangementCompleted"
            case "cancelled": "offers.arrangementCancelled"
            case "expired": "offers.arrangementExpired"
            default: "status.unknown"
            }
        }
        return switch offer.status {
        case "pending": "offers.statusPending"
        case "accepted": "offers.statusAccepted"
        case "declined": "offers.statusDeclined"
        case "cancelled": "offers.statusCancelled"
        case "expired": "offers.statusExpired"
        default: "status.unknown"
        }
    }

    static func closed(_ closed: PostClosed, offer: Bool) -> LocalizedStringKey {
        switch closed {
        case .demo: offer ? "offers.demoOffer" : "offers.demoRequest"
        case .ended: offer ? "offers.endedOffer" : "offers.endedRequest"
        case .unknown: "offers.unknownPost"
        }
    }

    static func reason(_ reason: SuggestionReason, _ locale: Locale) -> Text {
        let category = Text(LocalizedStringKey(DiscoveryCopy.category(reason.value)))
        let miles = DiscoveryCopy.miles(Double(reason.value) ?? 0, locale)
        return switch reason.kind {
        case .category: Text("offers.reasonCategory \(category)")
        case .resourceCategory: Text("offers.reasonResource \(category)")
        case .availability:
            Text("offers.reasonAvailability \(Text(LocalizedStringKey(DiscoveryCopy.status(reason.value))))")
        case .distance: Text("offers.reasonDistance \(miles)")
        case .distanceCounty: Text("offers.reasonDistanceCounty \(miles)")
        case .distanceUnknown: Text("offers.reasonDistanceUnknown")
        case .languages: Text("offers.reasonLanguages \(reason.value)")
        case .languagesAny: Text("offers.reasonLanguagesAny")
        case .needs: Text("offers.reasonNeeds \(reason.value)")
        case .needsAny: Text("offers.reasonNeedsAny")
        case .verified: Text("offers.reasonVerified")
        case .notVerified: Text("offers.reasonNotVerified")
        case .resourceVerified: Text("offers.reasonResourceVerified")
        case .other: Text(verbatim: reason.value)
        }
    }
}

/// An offer or ask as both sides see it.
struct OfferText: View {
    let offer: Offer
    let mine: Coordination
    @Environment(\.locale) private var locale

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(OffersCopy.status(offer, mine.agreement(offer))).bold()
            if let note = offer.note { Text(verbatim: note) }
            if offer.pending { Text("offers.expires \(DiscoveryCopy.time(offer.expiresAt, locale))").font(.footnote) }
        }
    }
}

/// A list that reads again when it appears, and says what happened at its top.
struct OffersScreen<Content: View>: View {
    let model: OffersModel
    @ViewBuilder let content: Content
    @Environment(\.locale) private var locale

    var body: some View {
        ScrollViewReader { list in
            List {
                Section {
                    Button("offers.refresh") { Task { await model.reload() } }
                        .disabled(model.busy)
                        .id("top")
                        .accessibilityIdentifier("offers.refresh")
                    if let notice = model.notice {
                        Text(LocalizedStringKey(notice)).accessibilityIdentifier("offers.notice")
                    }
                    if model.busy { ProgressView { Text("offers.loading") } }
                    if let failure = model.loadFailure {
                        Text(LocalizedStringKey(failure)).accessibilityIdentifier("offers.error")
                    }
                }
                content
            }
            // What was tapped can be far below, where neither the eye nor VoiceOver would notice the answer.
            .onChange(of: model.notice) { _, notice in
                guard let notice else { return }
                list.scrollTo("top", anchor: .top)
                let words = String.LocalizationValue(notice)
                AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale)))
                    .post()
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationBarTitleDisplayMode(.inline)
        .coveredInAppSwitcher()
        .task { await model.reload() }
    }
}
