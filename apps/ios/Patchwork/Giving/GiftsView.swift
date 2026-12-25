import SwiftUI

/// The signed-in member's own monthly and past gifts. Gifts are made and managed on the website.
struct GiftsView: View {
    @State private var model: GiftsModel
    /// The phone could not open the website, so its address is shown.
    @State private var unopened = false
    @Environment(\.locale) private var locale
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scenePhase

    init(member: Member) {
        _model = State(initialValue: GiftsModel(api: GivingAPI(api: member.api)))
    }

    var body: some View {
        List {
            status
            if let history = model.history { gifts(history) }
        }
        .screenTitle("giving.giftsTitle")
        .coveredInAppSwitcher(typed: false)
        .task { await model.load() }
        // Gifts are made and managed on the website, so they are read again when the person comes back.
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { Task { await model.load() } }
        }
        .onChange(of: model.failure) { _, failure in
            guard let failure else { return }
            let words = LocalizedStringResource(String.LocalizationValue(failure), locale: locale)
            AccessibilityNotification.Announcement(String(localized: words)).post()
        }
    }

    @ViewBuilder private var status: some View {
        if model.busy {
            HStack(spacing: 12) {
                ProgressView()
                Text("giving.loading")
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("gifts.loading")
        }
        if let failure = model.failure {
            Section {
                Text(LocalizedStringKey(failure)).accessibilityIdentifier("gifts.error")
                Button("listing.retry") { Task { await model.load() } }
                    .accessibilityIdentifier("gifts.retry")
            }
        }
    }

    @ViewBuilder private func gifts(_ history: GiftHistory) -> some View {
        if history.donations.isEmpty && history.subscriptions.isEmpty {
            Text("giving.empty").accessibilityIdentifier("gifts.empty")
        }
        if !history.subscriptions.isEmpty {
            Section("giving.monthly") {
                ForEach(history.subscriptions) { gift in
                    entry("gifts.monthly") {
                        Text("giving.perMonth \(GiftsModel.dollars(gift.amountMinor, locale: locale))").font(.headline)
                        Text(verbatim: gift.recipientName)
                        Text(LocalizedStringKey(GiftsModel.monthlyStatus(gift.status)))
                        switch GiftsModel.period(of: gift) {
                        case .renews(let end)?: Text("giving.renews \(day(end))")
                        case .ends(let end)?: Text("giving.ends \(day(end))")
                        case nil: EmptyView()
                        }
                    }
                }
            }
        }
        if !history.donations.isEmpty {
            Section("giving.past") {
                ForEach(history.donations) { gift in
                    entry("gifts.gift") {
                        Text(verbatim: GiftsModel.dollars(gift.amountMinor, locale: locale)).font(.headline)
                        Text(verbatim: gift.recipientName)
                        Text(verbatim: day(gift.createdAt))
                        Text(LocalizedStringKey(GiftsModel.giftStatus(gift.status)))
                    }
                }
            }
        }
        if history.canManage { manage }
    }

    private var manage: some View {
        Section {
            Text("giving.manageHelp")
            let url = GivingPages.manage(on: AppConfiguration.current.webOrigin)
            Button("giving.manage") {
                openURL(url) { unopened = !$0 }
            }
            .accessibilityIdentifier("gifts.manage")
            if unopened {
                Text("listing.unopened \(url.absoluteString)").textSelection(.enabled)
                    .accessibilityIdentifier("gifts.unopened")
            }
        }
    }

    /// One gift, read by a screen reader as one item.
    private func entry(_ identifier: String, @ViewBuilder _ lines: () -> some View) -> some View {
        VStack(alignment: .leading, spacing: 4, content: lines)
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier(identifier)
    }

    private func day(_ serverTime: String) -> String {
        ResourceListing.day(serverTime, utc: false, locale: locale)
            ?? String(localized: LocalizedStringResource("discovery.timeUnknown", locale: locale))
    }
}
