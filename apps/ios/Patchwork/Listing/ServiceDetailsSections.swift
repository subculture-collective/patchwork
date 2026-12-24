import SwiftUI

/// The words for a listing's services, so that the screen and the printed page say the same.
struct ServiceWording {
    let locale: Locale
    let now: Date

    struct Line: Identifiable {
        let id: String
        let text: String
    }

    /// One published part of a service, with when it was confirmed and where it came from.
    struct Part {
        let text: String
        let confirmed: String?
        let evidence: ServiceEvidence
        /// Set for a current application link.
        var apply: URL?
    }

    func line(_ copy: String.LocalizationValue) -> String {
        String(localized: LocalizedStringResource(copy, locale: locale))
    }

    func notes(_ profile: ServiceProfile) -> [Line] {
        var notes: [Line] = []
        if !profile.organizationName.isEmpty { notes.append(Line(id: "organization", text: profile.organizationName)) }
        if profile.fromWebsite { notes.append(Line(id: "fromWebsite", text: line("services.fromWebsite"))) }
        if profile.unreadable { notes.append(Line(id: "unreadable", text: line("services.incomplete"))) }
        return notes
    }

    /// What holds at this moment. It is never printed: paper cannot say later that it stopped being true.
    func today(_ service: ListedService) -> [Line] {
        let schedule: String.LocalizationValue = switch service.schedule(at: now, now: now) {
        case .open: "services.scheduleOpen"
        case .closed: "services.scheduleClosed"
        case .unknown: "services.scheduleUnknown"
        }
        var lines = [Line(id: "schedule", text: line(schedule))]
        if let next = service.nextOpening(after: now), let hours = service.hours?.value, let zone = hours.zone {
            let moment = ServiceTime.moment(next, zone: zone, locale: locale)
            lines.append(Line(id: "next", text: line("services.nextOpening \(moment) \(hours.zoneName)")))
        }
        if service.changedToday(now: now) { lines.append(Line(id: "changed", text: line("services.changedToday"))) }
        return lines
    }

    func parts(_ service: ListedService) -> [Part] {
        // A confirmation is a moment, so its day is the place's too, or the UTC day without one.
        let zone = service.hours?.value?.zone ?? .gmt
        var parts: [Part] = []
        func add(_ text: String, _ evidence: ServiceEvidence, apply: URL? = nil) {
            parts.append(Part(text: text, confirmed: confirmed(evidence, zone: zone), evidence: evidence, apply: apply))
        }
        if let fact = service.hours { add(hours(fact), fact.evidence) }
        for key in ServiceFactKey.allCases {
            guard let fact = service.facts[key] else { continue }
            let value = fact.values?.map { word($0, for: key) }.joined(separator: ", ") ?? ""
            let text = field(label(key), value.isEmpty ? line("services.unknown") : value)
            add(marked(text, fact.evidence), fact.evidence)
        }
        if let fact = service.application {
            // Only a current link is offered; an old one is named but cannot be followed.
            let link = fact.evidence.current(at: now) ? fact.values?.first.flatMap(ResourceListing.webLink) : nil
            let name = line("services.apply")
            if let link {
                add(name, fact.evidence, apply: link)
            } else {
                add(fact.values == nil ? field(name, line("services.unknown")) : marked(name, fact.evidence), fact.evidence)
            }
        }
        return parts
    }

    func rule(_ rule: ServiceRule, _ status: RuleStatus) -> String {
        let result: String.LocalizationValue = switch status {
        case .met: "services.ruleMet"
        case .notMet: "services.ruleNotMet"
        case .unknown: "services.ruleUnknown"
        }
        var words = [rule.description, line(result)].filter { !$0.isEmpty }
        if rule.test == nil { words.append(line("services.checkWithProvider")) }
        return marked(words.joined(separator: " · "), rule.evidence)
    }

    func match(_ status: MatchStatus) -> String {
        let copy: String.LocalizationValue = switch status {
        case .potentialMatch: "services.matchPotential"
        case .notMet: "services.matchNotMet"
        case .moreInformation: "services.matchMore"
        }
        return line(copy)
    }

    func question(_ question: ServiceQuestion) -> String {
        let copy: String.LocalizationValue = switch question {
        case .ageYears: "services.questionAge"
        case .householdSize: "services.questionHousehold"
        case .annualIncome: "services.questionIncome"
        case .state: "services.questionState"
        case .veteran: "services.questionVeteran"
        case .pregnantOrPostpartum: "services.questionPregnant"
        }
        return line(copy)
    }

    /// Nil for evidence without a source name.
    func source(_ evidence: ServiceEvidence) -> String? {
        evidence.sourceName.isEmpty ? nil : line("services.source \(evidence.sourceName)")
    }

    func confirmed(_ evidence: ServiceEvidence, zone: TimeZone) -> String? {
        guard let date = evidence.confirmedAt, date <= now else { return nil }
        let day = ServiceTime.day(date, zone: zone, locale: locale)
        return evidence.current(at: now) ? line("services.confirmed \(day)") : line("services.lastConfirmed \(day)")
    }

    /// `text`, marked when the evidence behind it is not current.
    private func marked(_ text: String, _ evidence: ServiceEvidence) -> String {
        evidence.current(at: now) ? text : "\(text) · \(line("services.needsConfirmation"))"
    }

    private func field(_ name: String, _ value: String) -> String {
        line("services.field \(name) \(value)")
    }

    private func hours(_ fact: HoursFact) -> String {
        let zoneName = fact.value?.zoneName ?? line("services.unknown")
        let title = marked(line("services.hours \(zoneName)"), fact.evidence)
        return ([title] + (fact.value.map(openingTimes) ?? [])).joined(separator: "\n")
    }

    /// The weekly hours, then the dates that differ, one to a line.
    func openingTimes(_ hours: ServiceHours) -> [String] {
        var lines: [String] = []
        let days: [String.LocalizationValue] = ["services.day0", "services.day1", "services.day2", "services.day3",
                                                "services.day4", "services.day5", "services.day6"]
        func times(_ interval: ServiceInterval) -> String {
            "\(ServiceTime.clock(interval.start))–\(ServiceTime.clock(interval.end))"
        }
        for weekly in hours.weekly {
            let text = field(line(days[weekly.day]), times(weekly.interval))
            let overnight = weekly.interval.end < weekly.interval.start
            lines.append(overnight ? "\(text) · \(line("services.nextDay"))" : text)
        }
        for (date, intervals) in hours.exceptions.sorted(by: { $0.key < $1.key }) {
            let day = ServiceTime.day(date, locale: locale)
            lines.append(intervals.isEmpty
                ? line("services.closedOn \(day)")
                : line("services.specialHours \(day) \(intervals.map(times).joined(separator: ", "))"))
        }
        return lines
    }

    func label(_ key: ServiceFactKey) -> String {
        let copy: String.LocalizationValue = switch key {
        case .delivery: "services.fieldDelivery"
        case .serviceArea: "services.fieldServiceArea"
        case .eligibilityNotes: "services.fieldRequirements"
        case .cost: "services.fieldCost"
        case .languages: "services.fieldLanguages"
        case .accessibility: "services.fieldAccessibility"
        case .documents: "services.fieldDocuments"
        case .appointment: "services.fieldAppointment"
        }
        return line(copy)
    }

    /// The fixed words of delivery and appointments. Everything else is the publisher's own text.
    func word(_ value: String, for key: ServiceFactKey) -> String {
        guard key == .delivery || key == .appointment else { return value }
        let copy: String.LocalizationValue? = switch value {
        case "in-person": "services.valueInPerson"
        case "remote": "services.valueRemote"
        case "hybrid": "services.valueHybrid"
        case "required": "services.valueRequired"
        case "recommended": "services.valueRecommended"
        case "walk-in": "services.valueWalkIn"
        default: nil
        }
        return copy.map(line) ?? value
    }
}

/// The web's "Services at this location": the check, then one section for each service.
struct ServiceDetailsSections: View {
    let profile: ServiceProfile
    let wording: ServiceWording
    @Binding var check: EligibilityCheck

    var body: some View {
        let questions = profile.questions(at: wording.now)
        Section {
            Text(wording.line("services.heading")).font(.title3.bold()).accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("services.heading")
            ForEach(wording.notes(profile)) { note in
                Text(note.text).accessibilityIdentifier("services.\(note.id)")
            }
            if !questions.isEmpty {
                Button(wording.line("services.check")) { check.toggle() }
                    .accessibilityValue(wording.line(check.shown ? "services.checkShown" : "services.checkHidden"))
                    .accessibilityIdentifier("services.check")
                if check.shown {
                    Text(wording.line("services.temporary")).accessibilityIdentifier("services.temporary")
                    ForEach(questions, id: \.self) { question in
                        QuestionRows(question: question, wording: wording, check: $check)
                    }
                    Button(wording.line("services.clear")) { check.typed = [:] }
                        .accessibilityIdentifier("services.clear")
                }
            }
        }
        // The keypad types the phone's decimal sign, whatever language the app is in.
        let answers = check.answers(decimalSeparator: Locale.current.decimalSeparator ?? ".")
        ForEach(Array(profile.services.enumerated()), id: \.offset) { _, service in
            ServiceRows(service: service, wording: wording,
                        match: check.shown && !questions.isEmpty ? service.evaluate(answers, at: wording.now) : nil)
        }
    }
}

private struct ServiceRows: View {
    let service: ListedService
    let wording: ServiceWording
    /// Set while the check is open.
    let match: ServiceMatch?

    var body: some View {
        Section {
            Text(service.name).font(.headline).accessibilityAddTraits(.isHeader)
                .accessibilityIdentifier("\(tag).name")
            ForEach(wording.today(service)) { line in
                Text(line.text).bold().accessibilityIdentifier("\(tag).\(line.id)")
            }
            ForEach(Array(wording.parts(service).enumerated()), id: \.offset) { index, part in
                rows(part, index)
            }
            if service.incomplete {
                Text(wording.line("services.incomplete")).accessibilityIdentifier("\(tag).incomplete")
            }
            if let match {
                Text(wording.match(match.status)).bold().accessibilityIdentifier("\(tag).match")
                ForEach(Array(match.rules.enumerated()), id: \.offset) { index, status in
                    rows(service.rules[index], status, index)
                }
            }
        }
    }

    private var tag: String { "services.\(service.id)" }

    @ViewBuilder private func rows(_ part: ServiceWording.Part, _ index: Int) -> some View {
        if let link = part.apply {
            ServiceLink(title: part.text, url: link, wording: wording, identifier: "\(tag).apply")
            if let confirmed = part.confirmed { Text(confirmed).font(.footnote) }
        } else {
            dated(part.text, part.confirmed).accessibilityIdentifier("\(tag).part.\(index)")
        }
        source(part.evidence, identifier: "\(tag).source.\(index)")
    }

    @ViewBuilder private func rows(_ rule: ServiceRule, _ status: RuleStatus, _ index: Int) -> some View {
        let zone = service.hours?.value?.zone ?? .gmt
        dated(wording.rule(rule, status), wording.confirmed(rule.evidence, zone: zone))
            .accessibilityIdentifier("\(tag).rule.\(index)")
        source(rule.evidence, identifier: "\(tag).rule.\(index).source")
    }

    private func dated(_ text: String, _ confirmed: String?) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(text)
            if let confirmed { Text(confirmed).font(.footnote) }
        }
        .accessibilityElement(children: .combine)
    }

    @ViewBuilder private func source(_ evidence: ServiceEvidence, identifier: String) -> some View {
        if let title = wording.source(evidence) {
            ServiceLink(title: title, url: ResourceListing.webLink(evidence.sourceURL), wording: wording,
                        identifier: identifier)
        }
    }
}

/// A link to a source or an application. Without a usable address it is only its words.
private struct ServiceLink: View {
    let title: String
    let url: URL?
    let wording: ServiceWording
    let identifier: String
    @Environment(\.openURL) private var openURL
    // Not private: that would make the memberwise initializer private too.
    @State var failed = false

    var body: some View {
        if let url {
            Button(title) { openURL(url) { accepted in failed = !accepted } }
                .accessibilityIdentifier(identifier)
            if failed { Text(wording.line("listing.unopened \(url.absoluteString)")).textSelection(.enabled) }
        } else {
            Text(title)
        }
    }
}

/// One question. A yes or no question has a row for each choice, and each is read with the question.
private struct QuestionRows: View {
    let question: ServiceQuestion
    let wording: ServiceWording
    @Binding var check: EligibilityCheck

    var body: some View {
        if question.kind == .yesNo {
            Text(title).accessibilityAddTraits(.isHeader)
            ForEach(["", "true", "false"], id: \.self) { choice in
                row(choice)
            }
        } else {
            field
        }
    }

    private var title: String { wording.question(question) }
    private var identifier: String { "services.question.\(question.rawValue)" }
    private var typed: String { check.typed[question] ?? "" }

    private func row(_ choice: String) -> some View {
        let answer = word(choice)
        let spoken = "\(title) \(answer)"
        return Button { check.typed[question] = choice } label: {
            HStack {
                Text(answer)
                Spacer()
                if typed == choice { Image(systemName: "checkmark").accessibilityHidden(true) }
            }
        }
        .accessibilityLabel(spoken)
        .accessibilityAddTraits(typed == choice ? .isSelected : [])
        .accessibilityIdentifier("\(identifier).\(choice.isEmpty ? "skip" : choice)")
    }

    private var field: some View {
        let state = question.kind == .state
        let separator = Locale.current.decimalSeparator ?? "."
        let invalid = !typed.isEmpty && question.answer(typed, decimalSeparator: separator) == nil
        return VStack(alignment: .leading, spacing: 4) {
            Text(title).accessibilityHidden(true)
            TextField(text: Binding(get: { typed }, set: { check.typed[question] = $0 })) { EmptyView() }
                .textFieldStyle(.roundedBorder)
                .keyboardType(state ? .asciiCapable : .decimalPad)
                .textInputAutocapitalization(state ? .characters : .never)
                .autocorrectionDisabled()
                .submitLabel(.done)
                .accessibilityLabel(title)
                .accessibilityIdentifier(identifier)
                .onChange(of: typed) { _, text in
                    if state && text.count > 2 { check.typed[question] = String(text.prefix(2)) }
                }
            if invalid {
                Text(wording.line(state ? "services.invalidState" : "services.invalidNumber"))
                    .font(.footnote).accessibilityIdentifier("\(identifier).invalid")
            }
        }
    }

    private func word(_ choice: String) -> String {
        switch choice {
        case "true": wording.line("services.yes")
        case "false": wording.line("services.no")
        default: wording.line("services.skip")
        }
    }
}
