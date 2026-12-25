import SwiftUI

/// Where reporting and blocking are, what Patchwork cannot do yet, and whether it is paused.
struct SafetyView: View {
    var body: some View {
        List {
            Section { Text("outcomes.notEmergency") }
            Section("safety.howReport") { Text("safety.howReportHelp") }
            Section("safety.howBlock") { Text("safety.howBlockHelp") }
            Section("safety.list") {
                Text("safety.listUnavailable").accessibilityIdentifier("safety.listUnavailable")
            }
            Section("safety.service") {
                ServiceDetails()
                CheckService().accessibilityIdentifier("service.check")
            }
        }
        .screenTitle("safety.title")
        .navigationBarTitleDisplayMode(.inline)
    }
}

/// Above every tab: that the service is paused, and what still works.
struct ServiceNotice: View {
    @Environment(ServiceMonitor.self) var service
    @Environment(\.locale) var locale

    var body: some View {
        if let title = service.state.warning {
            DisclosureGroup {
                // Moderators may have written a lot, and the screen below must stay usable.
                ScrollView {
                    VStack(alignment: .leading, spacing: 8) {
                        ServiceDetails(titled: false)
                        CheckService().accessibilityIdentifier("restriction.check")
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(height: 200)
            } label: {
                Text(LocalizedStringKey(title)).font(.headline).foregroundStyle(Color.primary)
                    .accessibilityIdentifier("restriction.service")
            }
            .modifier(Bar())
            .onChange(of: title, initial: true) {
                let words = LocalizedStringResource(String.LocalizationValue(title), locale: locale)
                AccessibilityNotification.Announcement(String(localized: words)).post()
            }
        }
    }
}

/// Says that the policies wait to be accepted, and leads to the Account tab, which asks for that.
struct ConsentNotice: View {
    let openAccount: () -> Void
    @Environment(NativeAuth.self) var auth

    var body: some View {
        if auth.state.phase == .consent {
            VStack(alignment: .leading, spacing: 4) {
                Text("safety.consent").font(.headline).accessibilityIdentifier("restriction.consent")
                Button("safety.consentOpen", action: openAccount)
                    .accessibilityIdentifier("restriction.consent.open")
            }
            .modifier(Bar())
        }
    }
}

private struct Bar: ViewModifier {
    func body(content: Content) -> some View {
        content
            .padding(.horizontal)
            .padding(.vertical, 8)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.quaternary)
    }
}

private struct ServiceDetails: View {
    /// Whether it says the state itself, or only what follows from it.
    var titled = true
    @Environment(ServiceMonitor.self) var service

    var body: some View {
        if titled { Text(LocalizedStringKey(service.state.words)).accessibilityIdentifier("service.state") }
        if case .paused(let message) = service.state {
            // Moderators write this one, so it is shown as it came.
            if !message.isEmpty { Text(verbatim: message).accessibilityIdentifier("service.message") }
            Text("safety.servicePausedHelp")
        }
    }
}

private struct CheckService: View {
    @Environment(ServiceMonitor.self) var service

    var body: some View {
        Button("safety.serviceCheck") { Task { await service.check() } }.disabled(service.checking)
    }
}
