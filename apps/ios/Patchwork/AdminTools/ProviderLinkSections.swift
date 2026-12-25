import SwiftUI

/// For moderators, on the page of a listing that no organization manages: links that let its provider confirm or
/// correct it without an account. The app sends nothing to a provider.
struct ProviderLinkSections: View {
    let model: AdminToolModel<ProviderLink>
    let listing: String
    @Environment(\.locale) var locale

    var body: some View {
        Section {
            Text("provider.title").font(.headline).accessibilityAddTraits(.isHeader)
            if model.denied {
                Text("moderation.denied").accessibilityIdentifier("provider.denied")
            } else {
                Text("provider.help").accessibilityIdentifier("provider.help")
            }
        }
        if !model.denied {
            AdminStatus(model: model, tag: "provider")
            if let address = model.secret {
                NewAddress(address: address, title: "provider.created", tag: "provider")
            }
            form
            AdminEntries(model: model, title: "provider.made", none: "provider.none", tag: "provider", entry: row)
        }
    }

    private var form: some View {
        Section {
            PostTextField(title: "provider.recipient", identifier: "provider.recipient",
                          text: Binding { model.form.recipient } set: { text in model.edit { $0.recipient = text } })
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .disabled(!model.writable)
            Text("provider.recipientLimit").font(.footnote)
                .foregroundStyle(model.form.recipient.isEmpty || model.form.recipientValid ? Color.secondary : .red)
            PostTextField(title: "provider.page", identifier: "provider.page",
                          text: Binding { model.form.page } set: { text in model.edit { $0.page = text } })
                .keyboardType(.URL)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .disabled(!model.writable)
            if !model.form.page.isEmpty, !model.form.pageValid {
                Text("provider.pageInvalid").font(.footnote).foregroundStyle(.red)
            }
            Button("provider.create") {
                closeKeyboard()
                model.ask(model.form.link(for: listing))
            }
            .disabled(!model.ready || !model.form.recipientValid || !model.form.pageValid)
            .accessibilityIdentifier("provider.create")
        }
    }

    @ViewBuilder private func row(_ index: Int, _ link: ProviderLink) -> some View {
        VStack(alignment: .leading) {
            Text(verbatim: link.recipient).font(.headline)
            Text(verbatim: link.page)
            Text(LocalizedStringKey(link.status.words))
            Text("provider.dates \(day(link.createdAt)) \(day(link.expiresAt))")
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("provider.item.\(index)")
        if link.open {
            Button("provider.revoke", role: .destructive) { model.ask(.revokeLink(link)) }
                .disabled(!model.ready)
                .accessibilityLabel(Text("provider.revokeNamed \(link.recipient)"))
                .accessibilityIdentifier("provider.revoke.\(index)")
        }
    }

    private func day(_ time: String) -> String { adminTime(time, locale, clock: .omitted) }
}
