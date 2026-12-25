import Foundation

/// A date and time as picked, before it belongs to a zone. `wall` holds what the clock reads as if its zone
/// were UTC, where every time exists once. When the clocks go back a time happens twice, and `later` says which
/// of the two is meant.
struct PickedTime: Equatable {
    var wall: Date?
    var later: Bool?
}

/// A window being written. `zone` is the name of the one its times were picked in, and does not follow the phone.
struct ScheduleDraft: Equatable {
    var start = PickedTime()
    var end = PickedTime()
    var zone: String?
}

/// Why a written window cannot be sent.
enum ScheduleProblem: Error, Equatable {
    case missing, skipped, repeated, order, past, tooLong
}

enum ScheduleTime {
    /// Reads and writes `PickedTime.wall`.
    static var wallCalendar: Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 0)!
        return calendar
    }

    /// The server takes named zones only. A phone set to a bare offset writes in UTC, and the screen says so.
    static func zoneName(_ phone: TimeZone) -> String {
        let name = phone.identifier
        return name.hasPrefix("GMT+") || name.hasPrefix("GMT-") ? "UTC" : name
    }

    /// The instants a picked time can mean, earliest first: none when the clocks jump over it, two when they go
    /// back over it, otherwise one.
    static func instants(_ wall: Date, in zone: TimeZone) -> [Date] {
        // The offsets in use a day before and a day after cover both sides of a clock change.
        Set([-86_400.0, 86_400].map { zone.secondsFromGMT(for: wall + $0) })
            .map { (instant: wall - TimeInterval($0), offset: $0) }
            .filter { zone.secondsFromGMT(for: $0.instant) == $0.offset }
            .map { $0.instant }
            .sorted()
    }

    /// The offset `zone` has at `instant`, as in `-05:00`.
    static func offset(_ instant: Date, in zone: TimeZone) -> String {
        let seconds = zone.secondsFromGMT(for: instant)
        let minutes = abs(seconds) / 60
        return String(format: "%@%02d:%02d", seconds < 0 ? "-" : "+", minutes / 60, minutes % 60)
    }

    /// An instant with the offset `zone` has then, which the server checks against the zone's name.
    static func wire(_ instant: Date, in zone: TimeZone) -> String {
        let wall = instant + TimeInterval(zone.secondsFromGMT(for: instant))
        let time = wallCalendar.dateComponents([.year, .month, .day, .hour, .minute, .second], from: wall)
        return String(format: "%04d-%02d-%02dT%02d:%02d:%02d", time.year!, time.month!, time.day!,
                      time.hour!, time.minute!, time.second!) + offset(instant, in: zone)
    }

    /// A date and time as `zone` has it, with its offset, so the two 01:30s of one night can be told apart.
    static func text(_ instant: Date, in zone: TimeZone, locale: Locale) -> String {
        let style = Date.FormatStyle(date: .abbreviated, time: .shortened, locale: locale,
                                     calendar: Calendar(identifier: .gregorian), timeZone: zone)
        return "\(instant.formatted(style)) (\(offsetName(instant, in: zone)))"
    }

    /// As in `UTC-05:00`.
    static func offsetName(_ instant: Date, in zone: TimeZone) -> String {
        "UTC" + offset(instant, in: zone)
    }

    /// The next full hour on the clock in `zone`, offered when a time is first chosen.
    static func nextHour(after now: Date, in zone: TimeZone) -> Date {
        let wall = now + TimeInterval(zone.secondsFromGMT(for: now))
        return Date(timeIntervalSinceReferenceDate: (wall.timeIntervalSinceReferenceDate / 3600).rounded(.down) * 3600 + 3600)
    }

    /// The pickers keep the seconds of the time they started from, and a window is chosen to the minute.
    static func minute(_ wall: Date) -> Date {
        Date(timeIntervalSinceReferenceDate: (wall.timeIntervalSinceReferenceDate / 60).rounded(.down) * 60)
    }
}

extension PickedTime {
    /// The instant meant in `zone`.
    func instant(in zone: TimeZone) throws -> Date {
        guard let wall else { throw ScheduleProblem.missing }
        let meant = ScheduleTime.instants(wall, in: zone)
        if meant.isEmpty { throw ScheduleProblem.skipped }
        if meant.count == 1 { return meant[0] }
        guard let later else { throw ScheduleProblem.repeated }
        return meant[later ? 1 : 0]
    }
}

extension ScheduleDraft {
    /// The times as they are sent. It repeats the server's limits on a window, and the server still decides.
    func times(in zone: TimeZone, now: Date) throws -> (start: String, end: String) {
        let from = try start.instant(in: zone), to = try end.instant(in: zone)
        if from >= to { throw ScheduleProblem.order }
        if from <= now { throw ScheduleProblem.past }
        if to.timeIntervalSince(from) > 7 * 86_400 { throw ScheduleProblem.tooLong }
        return (ScheduleTime.wire(from, in: zone), ScheduleTime.wire(to, in: zone))
    }
}
