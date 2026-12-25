import SwiftUI

/// The form for one service. Every control of a repeated entry names its entry.
struct ServiceFormView: View {
    let model: ListingEditorModel
    let id: String
    /// Where a problem was, when the person came from the list of problems.
    let field: String?
    /// Leaves this screen and removes the service.
    let removeService: () -> Void
    @Environment(\.locale) private var locale
    @FocusState private var focused: String?
    @AccessibilityFocusState private var spoken: String?
    @State private var removal: Removal?

    private struct Removal {
        let name: String
        let run: () -> Void
    }

    private var words: ServiceFormWords { ServiceFormWords(locale: locale) }
    private var service: ServiceDraft? { model.services?.services.first { $0.id == id } }

    var body: some View {
        ScrollViewReader { scroll in
            Form {
                if let service {
                    heading(service)
                    Section {
                        ForEach(ServicePart.allCases) { part($0, service) }
                    }
                    hours(service)
                    rules(service)
                    Section {
                        Button(role: .destructive) {
                            // A service added here with nothing in it goes without a question.
                            let empty = service.isNew && service.name.isEmpty && service.values.isEmpty
                                && service.hours == nil && service.rules.isEmpty
                            remove(words.name(service), asking: !empty, removeService)
                        } label: {
                            Text("serviceEditor.removeService \(words.name(service))")
                        }
                        .accessibilityIdentifier("serviceEditor.removeService")
                    }
                }
            }
            .disabled(model.busy)
            .scrollDismissesKeyboard(.immediately)
            .task {
                guard let field else { return }
                // The form lays itself out first, or there is nothing to scroll to.
                try? await Task.sleep(for: .milliseconds(600))
                scroll.scrollTo(field, anchor: .center)
                focused = field
                spoken = field
            }
        }
        .navigationTitle(Text(verbatim: service.map(words.name) ?? ""))
        .navigationBarTitleDisplayMode(.inline)
        .alert(Text("serviceEditor.removeTitle \(removal?.name ?? "")"), isPresented: confirming,
               presenting: removal) { removal in
            Button("serviceEditor.removeConfirm", role: .destructive) { perform(removal.run) }
            Button("listingEditor.keepEditing", role: .cancel) {}
        } message: { _ in
            Text("serviceEditor.removeBody")
        }
    }

    private var confirming: Binding<Bool> {
        Binding { removal != nil } set: { shown in
            if !shown { removal = nil }
        }
    }

    /// Removes an entry, after asking when it holds something.
    private func remove(_ name: String, asking: Bool, _ run: @escaping () -> Void) {
        if asking { removal = Removal(name: name, run: run) } else { perform(run) }
    }

    private func perform(_ run: () -> Void) {
        run()
        AccessibilityNotification.Announcement(words.line("serviceEditor.removed")).post()
    }

    private func change(_ change: @escaping (inout ServiceDraft) -> Void) {
        model.editService(id, change)
    }

    private func heading(_ service: ServiceDraft) -> some View {
        Section {
            input("name", "serviceEditor.name", read: { $0.name }) { $0.name = $1 }
            if !service.isNew {
                if service.partlyUnread {
                    Text("serviceEditor.noReconfirm").font(.footnote)
                } else {
                    Toggle("serviceEditor.reconfirm", isOn: Binding { service.reconfirm } set: { value in
                        change { $0.reconfirm = value }
                    })
                    .accessibilityIdentifier("serviceEditor.reconfirm")
                }
            }
        }
    }

    /// A text field with what is wrong with it, or how to fill it in. `read` gets the service as it is now: a field
    /// that falls back to the text of the last redraw loses fast typing.
    private func input(_ key: String, _ title: LocalizedStringKey, read: @escaping (ServiceDraft) -> String?,
                       axis: Axis = .horizontal, keyboard: UIKeyboardType = .default, help: LocalizedStringKey? = nil,
                       set: @escaping (inout ServiceDraft, String) -> Void) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            PostTextField(title: title, identifier: "serviceEditor.\(key)",
                          text: Binding { service.flatMap(read) ?? "" } set: { new in change { set(&$0, new) } },
                          axis: axis)
                .keyboardType(keyboard)
                .autocorrectionDisabled(keyboard != .default)
                .textInputAutocapitalization(keyboard == .default ? .sentences : .never)
                .focused($focused, equals: key)
                .accessibilityFocused($spoken, equals: key)
            if let problem = model.problems.first(where: { $0.service == id && $0.field == key }) {
                Text(words.message(problem.issue)).font(.footnote).foregroundStyle(.red)
            } else if let help {
                Text(help).font(.footnote).foregroundStyle(.secondary)
            }
        }
        .id(key)
    }

    @ViewBuilder private func part(_ part: ServicePart, _ service: ServiceDraft) -> some View {
        let label = title(part)
        let read: (ServiceDraft) -> String? = { $0.values[part] }
        let set: (inout ServiceDraft, String) -> Void = { $0.values[part] = $1.isEmpty ? nil : $1 }
        if service.locked.contains(part) {
            VStack(alignment: .leading, spacing: 4) {
                Text(label)
                Text("serviceEditor.kept").font(.footnote)
            }
            .accessibilityElement(children: .combine)
        } else {
            switch part.kind {
            case .choice:
                Picker(label, selection: Binding { read(service) ?? "" } set: { new in change { set(&$0, new) } }) {
                    Text("serviceEditor.unknown").tag("")
                    ForEach(part.choices, id: \.self) { Text(words.choice($0, of: part)).tag($0) }
                }
                .accessibilityIdentifier("serviceEditor.\(part.rawValue)")
            case .list:
                input(part.rawValue, label, read: read, axis: .vertical, help: "serviceEditor.lines", set: set)
            case .text:
                input(part.rawValue, label, read: read, axis: .vertical, set: set)
            case .link:
                input(part.rawValue, label, read: read, keyboard: .URL, set: set)
            }
        }
    }

    private func title(_ part: ServicePart) -> LocalizedStringKey {
        switch part {
        case .serviceArea: "services.fieldServiceArea"
        case .eligibilityNotes: "services.fieldRequirements"
        case .cost: "services.fieldCost"
        case .languages: "services.fieldLanguages"
        case .accessibility: "services.fieldAccessibility"
        case .documents: "services.fieldDocuments"
        case .delivery: "services.fieldDelivery"
        case .appointment: "services.fieldAppointment"
        case .application: "serviceEditor.application"
        }
    }

    // MARK: Hours

    @ViewBuilder private func hours(_ service: ServiceDraft) -> some View {
        if service.hoursLocked {
            Section("serviceEditor.hours") { Text("serviceEditor.kept") }
        } else if let hours = service.hours {
            Section("serviceEditor.hours") {
                input("zone", "serviceEditor.timezone", read: { $0.hours?.zone }, keyboard: .asciiCapable,
                      help: "serviceEditor.timezoneHelp") { $0.hours?.zone = $1 }
                Text("serviceEditor.timeHelp").font(.footnote)
                Text("serviceEditor.overnight").font(.footnote)
            }
            ForEach(Array(hours.weekly.enumerated()), id: \.element.id) { index, row in
                weekly(row, at: index)
            }
            Section {
                Button("serviceEditor.addWeekly") {
                    change { service in
                        let next = (service.hours?.weekly.map(\.id).max() ?? -1) + 1
                        service.hours?.weekly.append(WeeklyDraft(id: next))
                    }
                }
                .disabled(hours.weekly.count >= ServiceLimit.weekly)
                .accessibilityIdentifier("serviceEditor.addWeekly")
            }
            ForEach(Array(hours.dates.enumerated()), id: \.element.id) { index, row in
                date(row, at: index)
            }
            Section {
                Button("serviceEditor.addDate") {
                    change { service in
                        let next = (service.hours?.dates.map(\.id).max() ?? -1) + 1
                        service.hours?.dates.append(DateDraft(id: next))
                    }
                }
                .disabled(hours.dates.count >= ServiceLimit.dates)
                .accessibilityIdentifier("serviceEditor.addDate")
                Button("serviceEditor.clearHours", role: .destructive) {
                    let empty = hours.zone.isEmpty && hours.weekly.isEmpty && hours.dates.isEmpty
                    remove(words.line("serviceEditor.hours"), asking: !empty) { change { $0.hours = nil } }
                }
                .accessibilityIdentifier("serviceEditor.clearHours")
            }
        } else {
            Section("serviceEditor.hours") {
                Button("serviceEditor.addHours") { change { $0.hours = HoursDraft() } }
                    .accessibilityIdentifier("serviceEditor.addHours")
            }
        }
    }

    private func changeWeekly(_ row: Int, _ edit: @escaping (inout WeeklyDraft) -> Void) {
        change { service in
            guard let index = service.hours?.weekly.firstIndex(where: { $0.id == row }) else { return }
            if service.hours != nil { edit(&service.hours!.weekly[index]) }
        }
    }

    private func weekly(_ row: WeeklyDraft, at index: Int) -> some View {
        let name = words.line("serviceEditor.rowName \(words.day(row.day)) \(index + 1)")
        return Section {
            Picker("serviceEditor.day \(name)", selection: Binding { row.day } set: { day in
                changeWeekly(row.id) { $0.day = day }
            }) {
                ForEach(0..<7, id: \.self) { Text(words.day($0)).tag($0) }
            }
            .accessibilityIdentifier("serviceEditor.weekly.\(index).day")
            input("weekly.\(index).start", "serviceEditor.opens \(name)",
                  read: { $0.hours?.weekly.first { $0.id == row.id }?.start },
                  keyboard: .numbersAndPunctuation) { service, value in
                if let at = service.hours?.weekly.firstIndex(where: { $0.id == row.id }) {
                    service.hours?.weekly[at].start = value
                }
            }
            input("weekly.\(index).end", "serviceEditor.closes \(name)",
                  read: { $0.hours?.weekly.first { $0.id == row.id }?.end },
                  keyboard: .numbersAndPunctuation) { service, value in
                if let at = service.hours?.weekly.firstIndex(where: { $0.id == row.id }) {
                    service.hours?.weekly[at].end = value
                }
            }
            Button("serviceEditor.removeWeekly \(name)", role: .destructive) {
                remove(name, asking: !(row.start.isEmpty && row.end.isEmpty)) {
                    change { $0.hours?.weekly.removeAll { $0.id == row.id } }
                }
            }
            .accessibilityIdentifier("serviceEditor.weekly.\(index).remove")
        }
    }

    private func date(_ row: DateDraft, at index: Int) -> some View {
        let name = words.dateName(row, at: index)
        func changeDate(_ edit: @escaping (inout DateDraft) -> Void) {
            change { service in
                guard let at = service.hours?.dates.firstIndex(where: { $0.id == row.id }),
                      var date = service.hours?.dates[at] else { return }
                edit(&date)
                service.hours?.dates[at] = date
            }
        }
        return Section {
            Text(dateHeading(row)).font(.headline).accessibilityAddTraits(.isHeader)
            input("date.\(index).date", "serviceEditor.dateNumber \(index + 1)",
                  read: { $0.hours?.dates.first { $0.id == row.id }?.date }, keyboard: .numbersAndPunctuation,
                  help: "serviceEditor.dateHelp") { service, value in
                if let at = service.hours?.dates.firstIndex(where: { $0.id == row.id }) {
                    service.hours?.dates[at].date = value
                }
            }
            ForEach(Array(row.intervals.enumerated()), id: \.element.id) { at, times in
                let opening = words.line("serviceEditor.opening \(at + 1) \(name)")
                input("date.\(index).\(at).start", "serviceEditor.opens \(opening)",
                      read: { Self.interval($0, date: row.id, times.id)?.start },
                      keyboard: .numbersAndPunctuation) { service, value in
                    Self.set(&service, date: row.id, interval: times.id) { $0.start = value }
                }
                input("date.\(index).\(at).end", "serviceEditor.closes \(opening)",
                      read: { Self.interval($0, date: row.id, times.id)?.end },
                      keyboard: .numbersAndPunctuation) { service, value in
                    Self.set(&service, date: row.id, interval: times.id) { $0.end = value }
                }
                Button("serviceEditor.removeOpening \(opening)", role: .destructive) {
                    remove(opening, asking: !(times.start.isEmpty && times.end.isEmpty)) {
                        changeDate { $0.intervals.removeAll { $0.id == times.id } }
                    }
                }
                .accessibilityIdentifier("serviceEditor.date.\(index).\(at).remove")
            }
            Button("serviceEditor.addOpening \(name)") {
                changeDate { date in
                    let next = (date.intervals.map(\.id).max() ?? -1) + 1
                    date.intervals.append(IntervalDraft(id: next, start: "09:00", end: "17:00"))
                }
            }
            .disabled(row.intervals.count >= ServiceLimit.intervals)
            .accessibilityIdentifier("serviceEditor.date.\(index).addOpening")
            let title: LocalizedStringKey = row.intervals.isEmpty
                ? "serviceEditor.removeClosure \(name)" : "serviceEditor.removeSpecial \(name)"
            Button(title, role: .destructive) {
                remove(name, asking: !(row.date.isEmpty && row.intervals.isEmpty)) {
                    change { $0.hours?.dates.removeAll { $0.id == row.id } }
                }
            }
            .accessibilityIdentifier("serviceEditor.date.\(index).remove")
        }
    }

    private func dateHeading(_ row: DateDraft) -> LocalizedStringKey {
        row.intervals.isEmpty ? "serviceEditor.closedOn" : "serviceEditor.specialOn"
    }

    private static func interval(_ service: ServiceDraft, date: Int, _ interval: Int) -> IntervalDraft? {
        service.hours?.dates.first { $0.id == date }?.intervals.first { $0.id == interval }
    }

    private static func set(_ service: inout ServiceDraft, date: Int, interval: Int,
                            _ edit: (inout IntervalDraft) -> Void) {
        guard let row = service.hours?.dates.firstIndex(where: { $0.id == date }),
              let at = service.hours?.dates[row].intervals.firstIndex(where: { $0.id == interval }),
              var times = service.hours?.dates[row].intervals[at] else { return }
        edit(&times)
        service.hours?.dates[row].intervals[at] = times
    }

    // MARK: Requirements

    @ViewBuilder private func rules(_ service: ServiceDraft) -> some View {
        Section("serviceEditor.requirements") {
            if service.rulesLocked {
                Text("serviceEditor.kept")
            } else {
                Text("serviceEditor.rulesHelp").font(.footnote)
            }
        }
        if !service.rulesLocked {
            ForEach(Array(service.rules.enumerated()), id: \.element.id) { index, entry in
                rule(entry, at: index)
            }
            Section {
                Button("serviceEditor.addRule") {
                    change { service in
                        let next = (service.rules.map(\.id).max() ?? -1) + 1
                        service.rules.append(RuleEntry(id: next, draft: RuleDraft()))
                    }
                }
                .disabled(service.rules.count >= ServiceLimit.rules)
                .accessibilityIdentifier("serviceEditor.addRule")
            }
        }
    }

    private func rule(_ entry: RuleEntry, at index: Int) -> some View {
        let number = index + 1
        let name = words.line("serviceEditor.requirementNumber \(number)")
        func changeRule(_ edit: @escaping (inout RuleDraft) -> Void) {
            change { service in
                guard let at = service.rules.firstIndex(where: { $0.id == entry.id }),
                      var draft = service.rules[at].draft else { return }
                edit(&draft)
                service.rules[at].draft = draft
            }
        }
        return Section {
            Text(name).font(.headline).accessibilityAddTraits(.isHeader)
            if let rule = entry.draft {
                Picker("serviceEditor.question \(number)", selection: Binding { rule.question } set: { question in
                    changeRule { $0.ask(question) }
                }) {
                    ForEach(ServiceQuestion.allCases, id: \.self) { Text(words.question($0)).tag($0) }
                }
                .accessibilityIdentifier("serviceEditor.rule.\(index).question")
                Picker("serviceEditor.operator \(number)", selection: Binding { rule.comparison } set: { comparison in
                    changeRule { $0.comparison = comparison }
                }) {
                    let choices: [RuleOperator] = rule.question.kind == .number ? [.equals, .atMost, .atLeast] : [.equals]
                    ForEach(choices, id: \.self) { Text(words.comparison($0)).tag($0) }
                }
                .accessibilityIdentifier("serviceEditor.rule.\(index).operator")
                value(rule, entry: entry, at: index, changeRule)
                input("rule.\(index).description", "serviceEditor.description \(number)",
                      read: { $0.rules.first { $0.id == entry.id }?.draft?.description },
                      axis: .vertical) { service, text in
                    if let at = service.rules.firstIndex(where: { $0.id == entry.id }) {
                        service.rules[at].draft?.description = text
                    }
                }
            } else {
                Text("serviceEditor.kept")
            }
            Button("serviceEditor.removeRule \(number)", role: .destructive) {
                let empty = entry.raw == nil && (entry.draft?.description.isEmpty ?? true)
                remove(name, asking: !empty) { change { $0.rules.removeAll { $0.id == entry.id } } }
            }
            .accessibilityIdentifier("serviceEditor.rule.\(index).remove")
        }
    }

    @ViewBuilder private func value(_ rule: RuleDraft, entry: RuleEntry, at index: Int,
                                    _ changeRule: @escaping (@escaping (inout RuleDraft) -> Void) -> Void) -> some View {
        let title: LocalizedStringKey = "serviceEditor.value \(index + 1)"
        if rule.question.kind == .yesNo {
            Picker(title, selection: Binding { rule.value } set: { value in changeRule { $0.value = value } }) {
                Text("services.yes").tag("true")
                Text("services.no").tag("false")
            }
            .accessibilityIdentifier("serviceEditor.rule.\(index).value")
        } else {
            input("rule.\(index).value", title, read: { $0.rules.first { $0.id == entry.id }?.draft?.value },
                  keyboard: rule.question.kind == .number ? .decimalPad : .asciiCapable) { service, text in
                if let at = service.rules.firstIndex(where: { $0.id == entry.id }) {
                    service.rules[at].draft?.value = text
                }
            }
        }
    }
}
