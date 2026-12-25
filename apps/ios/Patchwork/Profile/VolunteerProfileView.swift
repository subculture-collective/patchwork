import SwiftUI

/// The signed-in person's own volunteer profile.
struct VolunteerProfileView: View {
    @State private var model: VolunteerProfileModel
    @State private var deleting = false

    init(member: Member) {
        _model = State(initialValue: VolunteerProfileModel(
            api: member.api, did: member.did, geography: Bundle.main.resourceURL ?? Bundle.main.bundleURL))
    }

    var body: some View {
        List {
            if let form = model.form {
                Group {
                    publicSection(form)
                    areaSection(form)
                    privateSection(form)
                }
                .disabled(model.busy)
            }
            actions
        }
        .scrollDismissesKeyboard(.interactively)
        .screenTitle("profile.title")
        .coveredInAppSwitcher(typed: false)
        .modifier(AsksBeforeLeaving(unsaved: model.unsaved))
        .task { await model.load() }
        .alert(Text("profile.delete.title"), isPresented: $deleting) {
            Button("profile.delete", role: .destructive) { Task { await model.delete() } }
            Button("profile.delete.keep", role: .cancel) {}
        } message: {
            Text("profile.delete.message")
        }
    }

    // MARK: The form

    private func publicSection(_ form: VolunteerForm) -> some View {
        Section {
            Field(title: "profile.name", identifier: "profile.name", text: binding(form, \.displayName))
            problem(.name, "profile.problem.name")
            Picker("profile.availability", selection: binding(form, \.availability)) {
                ForEach(options(VolunteerForm.availabilityValues, form.availability), id: \.self) { value in
                    Text(availabilityName(value)).tag(value)
                }
            }
            Field(title: "profile.bio", identifier: "profile.bio", text: binding(form, \.bio), lines: true)
            problem(.bio, "profile.problem.bio")
            Text("profile.capabilities").font(.headline)
            ForEach(offered(form.capabilities), id: \.self) { value in
                Toggle(isOn: capability(form, value)) { Text(capabilityName(value)) }
                    .accessibilityIdentifier("profile.capability.\(value)")
            }
            problem(.capabilities, "profile.problem.capabilities")
            Field(title: "profile.skills", identifier: "profile.skills",
                  text: binding(form, \.skills), hint: "profile.skills.hint", lines: true)
            problem(.skills, "profile.problem.list")
            Field(title: "profile.languages", identifier: "profile.languages",
                  text: binding(form, \.languages), hint: "profile.languages.hint")
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            problem(.languages, "profile.problem.languages")
        } header: {
            Text("profile.public")
        } footer: {
            Text("profile.public.help")
        }
    }

    private func areaSection(_ form: VolunteerForm) -> some View {
        Section {
            Field(title: "profile.area.label", identifier: "profile.area.label", text: binding(form, \.area.label))
            problem(.area, "profile.problem.area")
            if form.area.point != nil {
                Text("profile.area.point")
                Field(title: "profile.area.precision", identifier: "profile.area.precision",
                      text: binding(form, \.area.precision))
                    .keyboardType(.decimalPad)
                problem(.precision, "profile.problem.precision")
            }
            Field(title: "profile.area.search", identifier: "profile.area.search", text: $model.areaSearch)
                .autocorrectionDisabled()
            if model.areaUnknown {
                Text("profile.area.unknown").foregroundStyle(.red)
            }
            Button("profile.area.use") { Task { await model.useArea() } }
                .accessibilityIdentifier("profile.area.use")
            if !form.area.label.isEmpty || form.area.point != nil {
                Button("profile.area.remove", role: .destructive) { model.removeArea() }
            }
            Toggle("profile.noAddress", isOn: binding(form, \.area.noPermanentAddress))
                .accessibilityIdentifier("profile.noAddress")
        } header: {
            Text("profile.area")
        } footer: {
            Text("profile.area.help")
        }
    }

    private func privateSection(_ form: VolunteerForm) -> some View {
        Section {
            Field(title: "profile.email", identifier: "profile.email", text: binding(form, \.contactEmail))
                .keyboardType(.emailAddress)
                .textContentType(.emailAddress)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            problem(.email, "profile.problem.email")
            Field(title: "profile.windows", identifier: "profile.windows", text: binding(form, \.windows), lines: true)
            problem(.windows, "profile.problem.list")
        } header: {
            Text("profile.private")
        } footer: {
            Text("profile.private.help")
        }
    }

    // MARK: Saving

    /// Messages sit next to the buttons that cause them, so that they are on screen when they appear.
    private var actions: some View {
        Section {
            if model.conflicted {
                conflict
            }
            if let notice = model.notice {
                Text(LocalizedStringKey(notice)).accessibilityIdentifier("profile.notice")
            }
            if !model.problems.isEmpty {
                Text("profile.check").foregroundStyle(.red).accessibilityIdentifier("profile.check")
            }
            if let message = model.failureMessage {
                Text(LocalizedStringKey(message)).accessibilityIdentifier("profile.message")
            }
            if model.busy {
                ProgressView {
                    Text(model.form == nil ? LocalizedStringKey("profile.loading") : "profile.working")
                }
            }
            if model.form == nil {
                if !model.busy {
                    Button("profile.retry") { Task { await model.load() } }
                        .accessibilityIdentifier("profile.retry")
                }
            } else {
                Button { Task { await model.save() } } label: {
                    Text(model.published ? LocalizedStringKey("profile.save") : "profile.publish")
                }
                .disabled(model.busy || model.conflicted)
                .accessibilityIdentifier("profile.save")
                if model.published {
                    Button("profile.delete", role: .destructive) { deleting = true }
                        .disabled(model.busy || model.conflicted)
                        .accessibilityIdentifier("profile.delete")
                }
            }
        }
    }

    /// What was changed somewhere else, and the person's choice.
    @ViewBuilder private var conflict: some View {
        Text("profile.conflict").bold().accessibilityIdentifier("profile.conflict")
        if let server = model.serverForm {
            if model.changed.isEmpty {
                Text("profile.conflict.nothingShown")
            }
            ForEach(model.changed, id: \.self) { field in
                VStack(alignment: .leading) {
                    Text(title(field)).font(.caption).foregroundStyle(.secondary)
                    value(field, of: server)
                    if model.edited(field) {
                        Text("profile.conflict.both").font(.caption)
                    }
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("profile.conflict.\(String(describing: field))")
            }
            Button("profile.conflict.keep") { model.keepMine() }
                .accessibilityIdentifier("profile.conflict.keep")
            Button("profile.conflict.useSaved", role: .destructive) { model.useTheirs() }
                .accessibilityIdentifier("profile.conflict.useSaved")
        } else {
            Button("profile.conflict.compare") { Task { await model.compare() } }
                .disabled(model.busy)
                .accessibilityIdentifier("profile.conflict.compare")
        }
    }

    @ViewBuilder private func value(_ field: VolunteerField, of form: VolunteerForm) -> some View {
        switch field {
        case .name: text(form.displayName)
        case .availability: Text(availabilityName(form.availability))
        case .bio: text(form.bio)
        case .capabilities:
            ForEach(form.capabilities, id: \.self) { Text(capabilityName($0)) }
        case .skills: text(form.skills)
        case .languages: text(form.languages)
        case .area, .precision:
            text(form.area.label)
            if !form.area.precision.isEmpty { Text("profile.conflict.precision \(form.area.precision)") }
            if form.area.noPermanentAddress { Text("profile.noAddress") }
        case .email: text(form.contactEmail)
        case .windows: text(form.windows)
        }
    }

    private func text(_ value: String) -> Text {
        value.isEmpty ? Text("profile.conflict.empty") : Text(verbatim: value)
    }

    // MARK: Names and bindings

    private func title(_ field: VolunteerField) -> LocalizedStringKey {
        switch field {
        case .name: "profile.name"
        case .availability: "profile.availability"
        case .bio: "profile.bio"
        case .capabilities: "profile.capabilities"
        case .skills: "profile.skills"
        case .languages: "profile.languages"
        case .area, .precision: "profile.area"
        case .email: "profile.email"
        case .windows: "profile.windows"
        }
    }

    private func availabilityName(_ value: String) -> LocalizedStringKey {
        switch value {
        case "immediate": "profile.availability.immediate"
        case "within-24h": "profile.availability.withinDay"
        case "scheduled": "profile.availability.scheduled"
        case "unavailable": "profile.availability.unavailable"
        default: "profile.unknown \(value)"
        }
    }

    private func capabilityName(_ value: String) -> LocalizedStringKey {
        switch value {
        case "transport": "profile.capability.transport"
        case "food-delivery": "profile.capability.foodDelivery"
        case "translation": "profile.capability.translation"
        case "first-aid": "profile.capability.firstAid"
        case "childcare": "profile.capability.childcare"
        case "other": "profile.capability.other"
        default: "profile.unknown \(value)"
        }
    }

    /// One that this version does not know stays on, and can be turned off.
    private func offered(_ chosen: [String]) -> [String] {
        VolunteerForm.capabilityValues + chosen.filter { !VolunteerForm.capabilityValues.contains($0) }
    }

    /// A value from a newer server stays selected until the person chooses another.
    private func options(_ known: [String], _ current: String) -> [String] {
        known.contains(current) ? known : known + [current]
    }

    @ViewBuilder private func problem(_ field: VolunteerField, _ message: LocalizedStringKey) -> some View {
        if model.problems.contains(field) {
            Text(message).foregroundStyle(.red)
        }
    }

    private func binding<Value>(_ form: VolunteerForm,
                                _ path: WritableKeyPath<VolunteerForm, Value>) -> Binding<Value> {
        // Read from the model: `form` is from the last redraw, and a field that falls back to it loses fast typing.
        Binding { (model.form ?? form)[keyPath: path] } set: { value in
            guard var next = model.form else { return }
            next[keyPath: path] = value
            model.edit(next)
        }
    }

    private func capability(_ form: VolunteerForm, _ value: String) -> Binding<Bool> {
        Binding { form.capabilities.contains(value) } set: { on in
            guard var next = model.form else { return }
            next.capabilities.removeAll { $0 == value }
            if on { next.capabilities.append(value) }
            model.edit(next)
        }
    }
}

/// A text field whose name stays in sight once something is typed.
private struct Field: View {
    let title: LocalizedStringKey
    let identifier: String
    @Binding var text: String
    var hint: LocalizedStringKey?
    var lines = false

    var body: some View {
        VStack(alignment: .leading) {
            Text(title).font(.caption).foregroundStyle(.secondary).accessibilityHidden(true)
            TextField(title, text: $text, prompt: hint.map { Text($0) }, axis: lines ? .vertical : .horizontal)
                .accessibilityIdentifier(identifier)
        }
    }
}
