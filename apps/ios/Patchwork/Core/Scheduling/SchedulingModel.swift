import Foundation
import Observation

/// The time window on one connection's screen. What was picked and read is only in memory, and goes with the
/// screen or the session.
@MainActor @Observable
final class SchedulingModel {
    /// What the server last sent. A connection without a window has one with a nil `window`.
    struct Read: Equatable {
        let window: TimeWindow?
    }

    /// Something to tell the member, as a catalog key. `done` says that a change was made, and `fromForm` that it
    /// is about the window being written.
    struct Notice: Equatable {
        let key: String
        var done = false
        var fromForm = false
    }

    /// Nil until the server has sent it and after it could not be read again. Nothing can be changed without it.
    private(set) var read: Read?
    private(set) var draft = ScheduleDraft()
    private(set) var sending = false
    private(set) var loadFailure: String?
    private(set) var notice: Notice?
    /// What was sent without a clear answer, and the key it went with. The server applies a key once.
    @ObservationIgnored private var unanswered: (command: ScheduleCommand, key: String)?
    /// Only the answer to the newest read is shown.
    @ObservationIgnored private var asked = 0
    private let api: SchedulingAPI

    init(api: SchedulingAPI) {
        self.api = api
    }

    func load() async {
        // Sending reads for itself when it is done.
        if !sending { await refresh() }
    }

    func edit(_ next: ScheduleDraft, phone: TimeZone) {
        guard !sending else { return }
        var next = next
        let empty = next.start.wall == nil && next.end.wall == nil
        next.zone = empty ? nil : next.zone ?? ScheduleTime.zoneName(phone)
        draft = next
        notice = nil
    }

    func propose(phone: TimeZone, now: Date = .now) async {
        guard !sending, let read, TimeWindow.canPropose(read.window, api.did) else { return }
        let name = draft.zone ?? ScheduleTime.zoneName(phone)
        guard let zone = TimeZone(identifier: name) else { return }
        do {
            let times = try draft.times(in: zone, now: now)
            await send(.propose(startAt: times.start, endAt: times.end, timezone: name,
                                expectedVersion: read.window?.version), fromForm: true)
        } catch {
            guard let problem = error as? ScheduleProblem else { return }
            notice = Notice(key: Self.problem(problem), fromForm: true)
        }
    }

    /// `version` is the one of the window the member was looking at.
    func decide(_ decision: WindowDecision, version: Int) async {
        guard !sending, let window = read?.window, window.version == version, window.allows(decision, api.did) else {
            return
        }
        await send(.decide(decision, expectedVersion: version), fromForm: false)
    }

    private func send(_ command: ScheduleCommand, fromForm: Bool) async {
        let key = unanswered.flatMap { $0.command == command ? $0.key : nil } ?? UUID().uuidString
        unanswered = (command, key)
        sending = true
        defer { sending = false }
        notice = nil
        // A read already under way would show the state from before.
        asked += 1
        var saved = false
        var refusal: String?
        do {
            try await api.send(command, key: key)
            saved = true
        } catch {
            let failure = Self.failed(error)
            if failure.changedNothing || failure.status == 400 { refusal = failure.code }
        }
        if saved || refusal != nil { unanswered = nil }
        await refresh()
        // After a lost answer, what the server lists says whether it arrived.
        if saved || refusal == nil && command.landed(read?.window, by: api.did) {
            finish(command)
        } else {
            notice = Notice(key: refusal.map(Self.refusal) ?? "offers.unconfirmed", fromForm: fromForm)
        }
    }

    private func finish(_ command: ScheduleCommand) {
        unanswered = nil
        switch command {
        case .propose:
            draft = ScheduleDraft()
            notice = Notice(key: "scheduling.sent", done: true)
        case .decide(.accept, _): notice = Notice(key: "scheduling.accepted", done: true)
        case .decide(.decline, _): notice = Notice(key: "scheduling.declined", done: true)
        case .decide(.cancel, _): notice = Notice(key: "scheduling.cancelled", done: true)
        }
    }

    private func refresh() async {
        asked += 1
        let ticket = asked
        loadFailure = nil
        do {
            let window = try await api.window()
            guard ticket == asked else { return }
            read = Read(window: window)
            if let command = unanswered?.command, command.landed(window, by: api.did) { finish(command) }
        } catch is CancellationError {
            // The screen closed.
        } catch {
            guard ticket == asked else { return }
            // What was shown may no longer be this person's to see.
            read = nil
            loadFailure = OffersModel.failure(Self.failed(error).code)
        }
    }

    private static func failed(_ error: Error) -> RequestFailure {
        error as? RequestFailure ?? RequestFailure(code: "REQUEST_FAILED")
    }

    private static func problem(_ problem: ScheduleProblem) -> String {
        switch problem {
        case .missing: "scheduling.problemMissing"
        case .skipped: "scheduling.skipped"
        case .repeated: "scheduling.repeated"
        case .order: "scheduling.problemOrder"
        case .past: "scheduling.problemPast"
        case .tooLong: "scheduling.problemLong"
        }
    }

    /// Why the server said no. Nothing was changed.
    static func refusal(_ code: String) -> String {
        switch code {
        case "STALE_SCHEDULE", "SCHEDULE_NOT_PENDING", "SCHEDULE_NOT_CONFIRMED", "SCHEDULE_NOT_FOUND": "offers.changed"
        case "SCHEDULE_NOT_PROPOSABLE": "scheduling.closed"
        case "SCHEDULE_CONFLICT": "scheduling.refusedConflict"
        case "SCHEDULE_EXPIRED": "scheduling.refusedExpired"
        case "COUNTER_PROPOSAL_FORBIDDEN", "SCHEDULE_DECISION_FORBIDDEN": "offers.refusedForbidden"
        case "INVALID_INTERVAL": "scheduling.refusedInterval"
        case "TIMEZONE_OFFSET_MISMATCH": "scheduling.refusedOffset"
        case "INVALID_TIMEZONE": "scheduling.refusedZone"
        default: InboxModel.refusal(code)
        }
    }
}
