import Foundation

/// The words of the services editor. Where the public screen already has one, it is the same one.
struct ServiceFormWords {
    let locale: Locale

    private var wording: ServiceWording { ServiceWording(locale: locale, now: .now) }

    func line(_ copy: String.LocalizationValue) -> String { wording.line(copy) }

    func day(_ day: Int) -> String {
        let days: [String.LocalizationValue] = ["services.day0", "services.day1", "services.day2", "services.day3",
                                                "services.day4", "services.day5", "services.day6"]
        return days.indices.contains(day) ? line(days[day]) : line("services.unknown")
    }

    func question(_ question: ServiceQuestion) -> String { wording.question(question) }

    func comparison(_ comparison: RuleOperator) -> String {
        switch comparison {
        case .equals: line("serviceEditor.equals")
        case .atMost: line("serviceEditor.atMost")
        case .atLeast: line("serviceEditor.atLeast")
        }
    }

    func label(_ part: ServicePart) -> String {
        ServiceFactKey(rawValue: part.rawValue).map(wording.label) ?? line("serviceEditor.application")
    }

    /// The fixed words of delivery and appointments.
    func choice(_ value: String, of part: ServicePart) -> String {
        ServiceFactKey(rawValue: part.rawValue).map { wording.word(value, for: $0) } ?? value
    }

    func name(_ service: ServiceDraft) -> String {
        let name = ListingField.trimmed(service.name)
        return name.isEmpty ? line("serviceEditor.newService") : name
    }

    func dateName(_ row: DateDraft, at index: Int) -> String {
        let date = ListingField.trimmed(row.date)
        return date.isEmpty ? line("serviceEditor.dateNumber \(index + 1)") : date
    }

    func message(_ issue: ServiceIssue) -> String {
        switch issue {
        case .missing: line("listingEditor.missing")
        case .notALink: line("listingEditor.notALink")
        case .tooLong(let limit): line("listingEditor.tooLong \(limit)")
        case .tooManyLines(let limit): line("serviceEditor.tooManyLines \(limit)")
        case .lineTooLong(let limit): line("serviceEditor.lineTooLong \(limit)")
        case .badTime: line("serviceEditor.badTime")
        case .sameTime: line("serviceEditor.sameTime")
        case .backwards: line("serviceEditor.backwards")
        case .badDate: line("serviceEditor.badDate")
        case .sameDate: line("serviceEditor.sameDate")
        case .badZone: line("serviceEditor.badTimezone")
        case .badNumber: line("services.invalidNumber")
        case .badState: line("services.invalidState")
        }
    }

    /// Where a problem is and what it is.
    func describe(_ problem: ServiceProblem, in services: ServicesDraft?) -> String {
        let parts = problem.field.split(separator: ".").map(String.init)
        let number = parts.count > 1 ? (Int(parts[1]) ?? 0) + 1 : 0
        let entry = switch parts.first ?? "" {
        case "organization": line("serviceEditor.organization")
        case "name": line("serviceEditor.name")
        case "zone": line("serviceEditor.timezone")
        case "weekly": line("serviceEditor.weeklyNumber \(number)")
        case "date": line("serviceEditor.dateNumber \(number)")
        case "rule": line("serviceEditor.requirementNumber \(number)")
        default: ServicePart(rawValue: problem.field).map(label) ?? problem.field
        }
        let service = services?.services.first { $0.id == problem.service }.map { "\(name($0)) · " } ?? ""
        return "\(service)\(entry): \(message(problem.issue))"
    }

    /// The names of what a service has filled in.
    func filled(_ service: ServiceDraft) -> String {
        var names = ServicePart.allCases.filter { !(service.values[$0] ?? "").isEmpty }.map(label)
        if service.hours != nil { names.append(line("serviceEditor.hours")) }
        if !service.rules.isEmpty { names.append(line("serviceEditor.requirements")) }
        return names.isEmpty ? line("serviceEditor.nothing") : names.joined(separator: ", ")
    }

    /// One version of a service, in full enough to choose between two.
    func summary(_ service: ServiceDraft?) -> String {
        guard let service else { return line("serviceEditor.removed") }
        var lines = [name(service)]
        for part in ServicePart.allCases {
            let value = service.values[part] ?? ""
            if value.isEmpty { continue }
            let shown = value.components(separatedBy: .newlines).map { choice($0, of: part) }.joined(separator: ", ")
            lines.append(line("services.field \(label(part)) \(shown)"))
        }
        if let hours = service.hours {
            lines.append(line("services.hours \(hours.zone)"))
            lines += hours.weekly.map { row -> String in
                let times = "\(row.start)–\(row.end)"
                return line("services.field \(day(row.day)) \(times)")
            }
            lines += hours.dates.map { row -> String in
                if row.intervals.isEmpty { return line("services.closedOn \(row.date)") }
                let times = row.intervals.map { "\($0.start)–\($0.end)" }.joined(separator: ", ")
                return line("services.specialHours \(row.date) \(times)")
            }
        }
        lines += service.rules.compactMap { $0.draft?.description }
        if service.reconfirm { lines.append(line("serviceEditor.willConfirm")) }
        return lines.joined(separator: "\n")
    }
}
