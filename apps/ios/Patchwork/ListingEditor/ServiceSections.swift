import SwiftUI

/// A screen of the editor. `field` is the entry to go to.
enum ServiceRoute: Hashable {
    case service(String, field: String?), preview
}

/// The services of the listing, in the editor's form.
struct ServiceSections: View {
    let model: ListingEditorModel
    let open: (ServiceRoute) -> Void
    let organizationFocus: FocusState<Bool>.Binding
    @Environment(\.locale) private var locale

    private var words: ServiceFormWords { ServiceFormWords(locale: locale) }

    var body: some View {
        if let services = model.services {
            Section {
                Text("serviceEditor.sourceNotice").font(.footnote)
                    .accessibilityIdentifier("serviceEditor.sourceNotice")
                if let published = model.original?.services, published.profile == nil, published.reviewed != nil {
                    Text("serviceEditor.replacesWebsite").font(.footnote)
                }
                organization(services)
            } header: {
                Text("services.heading")
            }
            .disabled(model.busy)
            Section {
                ForEach(services.services) { row($0) }
                Button("serviceEditor.addService") {
                    let service = ServiceDraft.new()
                    model.editServices { $0.services.append(service) }
                    open(.service(service.id, field: nil))
                }
                .disabled(services.services.count >= ServiceLimit.services)
                .accessibilityIdentifier("serviceEditor.addService")
                NavigationLink("serviceEditor.preview", value: ServiceRoute.preview)
                    .accessibilityIdentifier("serviceEditor.preview")
            }
            .disabled(model.busy)
        } else {
            Section {
                Text("serviceEditor.uneditable").accessibilityIdentifier("serviceEditor.uneditable")
            } header: {
                Text("services.heading")
            }
        }
    }

    @ViewBuilder private func organization(_ services: ServicesDraft) -> some View {
        let text = Binding { services.organization } set: { value in
            model.editServices { $0.organization = value }
        }
        VStack(alignment: .leading, spacing: 4) {
            PostTextField(title: "serviceEditor.organization", text: text)
                .focused(organizationFocus)
                .accessibilityIdentifier("serviceEditor.organization")
            if let problem = model.problems.first(where: { $0.service == nil }) {
                Text(words.message(problem.issue)).font(.footnote).foregroundStyle(.red)
            }
        }
        .id("organization")
    }

    @ViewBuilder private func row(_ service: ServiceDraft) -> some View {
        if service.opaque {
            VStack(alignment: .leading, spacing: 4) {
                Text(words.name(service))
                Text("serviceEditor.kept").font(.footnote)
            }
            .accessibilityElement(children: .combine)
        } else {
            NavigationLink(value: ServiceRoute.service(service.id, field: nil)) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(words.name(service))
                    Text(words.filled(service)).font(.footnote).foregroundStyle(.secondary)
                    if service.reconfirm { Text("serviceEditor.willConfirm").font(.footnote) }
                    if model.problems.contains(where: { $0.service == service.id }) {
                        Text("serviceEditor.attention").font(.footnote).foregroundStyle(.red)
                    }
                }
            }
            .accessibilityIdentifier("serviceEditor.service.\(service.id)")
        }
    }
}

/// What people will see, drawn by the same views as the public listing.
struct ServicePreviewView: View {
    let model: ListingEditorModel
    @Environment(\.locale) private var locale
    @State private var check = EligibilityCheck()

    var body: some View {
        List {
            Section { Text("serviceEditor.previewNote").font(.footnote) }
            if !model.problems.isEmpty {
                Section { Text("serviceEditor.previewFix") }
            } else if let profile = model.preview(now: .now), !profile.services.isEmpty || profile.unreadable {
                ServiceDetailsSections(profile: profile, wording: ServiceWording(locale: locale, now: .now),
                                       check: $check)
            } else {
                Section { Text("serviceEditor.previewNone") }
            }
        }
        .navigationTitle(Text("serviceEditor.preview"))
        .navigationBarTitleDisplayMode(.inline)
    }
}
