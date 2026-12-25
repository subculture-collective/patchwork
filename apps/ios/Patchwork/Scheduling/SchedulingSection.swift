import SwiftUI

/// The time window of one connection, on its screen. A connection that is no longer active shows only why a
/// change was not made, or that it may not have been.
struct SchedulingSection: View {
    let member: Member
    let connection: Agreement
    /// What the screen around it has read, and how often the member asked it to start over. The window is read
    /// again when either changes.
    let inbox: Inbox
    let asked: Int
    @Binding var model: SchedulingModel?
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.locale) private var locale
    /// The phone's zone. It changes how times look, never what is stored.
    @Environment(\.timeZone) private var phone
    /// The answer being asked about, and the version of the window it was asked about.
    @State var question: Question?

    struct Question: Equatable {
        let decision: WindowDecision
        let version: Int
    }

    private struct Moment: Equatable {
        let inbox: Inbox
        let asked: Int
        let front: Bool
    }

    var body: some View {
        if connection.active {
            Section("scheduling.heading") {
                Text("scheduling.description")
                    .task(id: Moment(inbox: inbox, asked: asked, front: scenePhase == .active)) {
                        if scenePhase == .active { await load() }
                    }
                content
            }
        } else if let notice = model?.notice, !notice.done {
            Section { words(notice.key, identifier: "scheduling.notice") }
        }
    }

    private func load() async {
        let current = model ?? SchedulingModel(api: SchedulingAPI(api: member.api, did: member.did,
                                                                 connection: connection.id))
        model = current
        await current.load()
    }

    @ViewBuilder private var content: some View {
        let read = model?.read
        let formShown = read.map { TimeWindow.mayPropose($0.window) } ?? false
        if let notice = model?.notice, !(notice.fromForm && formShown) { words(notice.key, identifier: "scheduling.notice") }
        if model?.sending == true { ProgressView { Text("scheduling.saving") } }
        if let model, let read {
            current(model, read.window)
            if formShown { form(model, read.window) }
        } else if let failure = model?.loadFailure {
            words(failure, identifier: "scheduling.error")
            Button("scheduling.retry") { Task { await load() } }
                .accessibilityIdentifier("scheduling.retry")
        } else {
            ProgressView { Text("scheduling.loading") }
        }
    }

    private func words(_ key: String, identifier: String) -> some View {
        Text(LocalizedStringKey(key)).accessibilityIdentifier(identifier)
    }

    private func heading(_ key: LocalizedStringKey) -> some View {
        Text(key).font(.headline).accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder private func current(_ model: SchedulingModel, _ window: TimeWindow?) -> some View {
        heading("scheduling.current")
        if let window {
            Text(status(window.status)).bold().accessibilityIdentifier("scheduling.status")
            if window.status == "proposed" {
                let who: LocalizedStringKey = window.proposerDid == member.did ? "scheduling.proposedByYou"
                    : "scheduling.proposedByThem"
                Text(who).accessibilityIdentifier("scheduling.proposer")
            }
            times(window)
            switch window.status {
            case "proposed", "confirmed", "expired": EmptyView()
            case "declined", "cancelled":
                if !window.canPropose { words("scheduling.theirTurn", identifier: "scheduling.theirTurn") }
            default: words("scheduling.unknown", identifier: "scheduling.unknown")
            }
            if window.allows(.accept, member.did) {
                Button("scheduling.accept") { act(model) { await $0.decide(.accept, version: window.version) } }
                    .disabled(model.sending)
                    .accessibilityIdentifier("scheduling.accept")
                asking(model, .decline, window.version)
            }
            if window.allows(.cancel, member.did) { asking(model, .cancel, window.version) }
        } else {
            words("scheduling.none", identifier: "scheduling.none")
        }
    }

    /// Afterwards only the one who declined or cancelled can propose again, so both ask first.
    private func asking(_ model: SchedulingModel, _ decision: WindowDecision, _ version: Int) -> some View {
        let decline = decision == .decline
        let title: LocalizedStringKey = decline ? "scheduling.decline" : "scheduling.cancel"
        let asks = Question(decision: decision, version: version)
        let heading: LocalizedStringKey = decline ? "scheduling.declineQuestion" : "scheduling.cancelQuestion"
        let explained: LocalizedStringKey = decline ? "scheduling.declineExplained" : "scheduling.cancelExplained"
        return Button(title, role: .destructive) { question = asks }
            .disabled(model.sending)
            .accessibilityIdentifier(decline ? "scheduling.decline" : "scheduling.cancel")
            // A question about a window that has since changed goes away.
            .alert(Text(heading), isPresented: Binding { question == asks } set: { if !$0 { question = nil } }) {
                Button(title, role: .destructive) { act(model) { await $0.decide(decision, version: version) } }
                Button("inbox.goBack", role: .cancel) {}
            } message: {
                Text(explained)
            }
    }

    private func status(_ status: String) -> LocalizedStringKey {
        switch status {
        case "proposed": "scheduling.statusProposed"
        case "confirmed": "scheduling.statusConfirmed"
        case "declined": "scheduling.statusDeclined"
        case "cancelled": "scheduling.statusCancelled"
        case "expired": "scheduling.statusExpired"
        default: "status.unknown"
        }
    }

    /// The window in the phone's zone and, when that is another one, in the zone it was proposed in.
    @ViewBuilder private func times(_ window: TimeWindow) -> some View {
        let here = ScheduleTime.zoneName(phone)
        Text("scheduling.inPhoneZone \(phone.identifier)").accessibilityIdentifier("scheduling.zone")
        Text("scheduling.startsAt \(ScheduleTime.text(window.start, in: phone, locale: locale))")
            .accessibilityIdentifier("scheduling.startsAt")
        Text("scheduling.endsAt \(ScheduleTime.text(window.end, in: phone, locale: locale))")
            .accessibilityIdentifier("scheduling.endsAt")
        if window.timezone != here {
            if let there = TimeZone(identifier: window.timezone) {
                Text("scheduling.inTheirZone \(window.timezone)").accessibilityIdentifier("scheduling.proposedZone")
                Text("scheduling.startsAt \(ScheduleTime.text(window.start, in: there, locale: locale))")
                    .accessibilityIdentifier("scheduling.proposedStartsAt")
                Text("scheduling.endsAt \(ScheduleTime.text(window.end, in: there, locale: locale))")
                    .accessibilityIdentifier("scheduling.proposedEndsAt")
            } else {
                Text("scheduling.zoneUnknown \(window.timezone)").accessibilityIdentifier("scheduling.proposedZone")
            }
        }
    }

    @ViewBuilder private func form(_ model: SchedulingModel, _ window: TimeWindow?) -> some View {
        let here = ScheduleTime.zoneName(phone)
        let name = model.draft.zone ?? here
        let zone = TimeZone(identifier: name) ?? phone
        heading("scheduling.proposeHeading")
        Text("scheduling.entryZone \(name)").accessibilityIdentifier("scheduling.entryZone")
        if name != here {
            Text("scheduling.zoneChanged \(here)").accessibilityIdentifier("scheduling.zoneChanged")
        }
        ScheduleTimeRows(title: "scheduling.start", identifier: "scheduling.start", zone: zone,
                         suggested: ScheduleTime.nextHour(after: .now, in: zone),
                         time: binding(model, \.start))
            .disabled(model.sending)
        ScheduleTimeRows(title: "scheduling.end", identifier: "scheduling.end", zone: zone,
                         suggested: model.draft.start.wall.map { $0 + 3600 }
                            ?? ScheduleTime.nextHour(after: .now + 3600, in: zone),
                         time: binding(model, \.end))
            .disabled(model.sending)
        if model.draft.zone != nil {
            Button("scheduling.clear") { model.edit(ScheduleDraft(), phone: phone) }
                .disabled(model.sending)
                .accessibilityIdentifier("scheduling.clear")
        }
        if let notice = model.notice, notice.fromForm { words(notice.key, identifier: "scheduling.notice") }
        let send: LocalizedStringKey = window?.status == "proposed" ? "scheduling.counter" : "scheduling.propose"
        Button(send) {
            act(model) { await $0.propose(phone: phone) }
        }
        .disabled(model.sending)
        .accessibilityIdentifier("scheduling.propose")
    }

    private func binding(_ model: SchedulingModel,
                         _ end: WritableKeyPath<ScheduleDraft, PickedTime>) -> Binding<PickedTime> {
        Binding { model.draft[keyPath: end] } set: {
            var draft = model.draft
            draft[keyPath: end] = $0
            model.edit(draft, phone: phone)
        }
    }

    /// Makes a change and says what came of it, which can be off the screen.
    private func act(_ model: SchedulingModel, _ change: @escaping @MainActor (SchedulingModel) async -> Void) {
        Task {
            await change(model)
            guard let key = model.notice?.key else { return }
            let words = String.LocalizationValue(key)
            AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale)))
                .post()
        }
    }
}

/// One end of the window being written, with what a clock change does to the time picked.
private struct ScheduleTimeRows: View {
    let title: LocalizedStringKey
    let identifier: String
    let zone: TimeZone
    let suggested: Date
    @Binding var time: PickedTime

    var body: some View {
        if let wall = time.wall {
            let meant = ScheduleTime.instants(wall, in: zone)
            // The picker works on what the clock reads, in a zone without clock changes, so that a time the
            // clocks skip or repeat stays as picked and can be said.
            DatePicker(title, selection: Binding { wall } set: {
                let next = ScheduleTime.minute($0)
                if next != wall { time = PickedTime(wall: next) }
            })
            .environment(\.timeZone, ScheduleTime.wallCalendar.timeZone)
            .environment(\.calendar, ScheduleTime.wallCalendar)
            .accessibilityIdentifier(identifier)
            if meant.isEmpty {
                Text("scheduling.skipped").foregroundStyle(.red).accessibilityIdentifier(identifier + ".skipped")
            } else if meant.count == 1 {
                Text(verbatim: ScheduleTime.offsetName(meant[0], in: zone)).font(.footnote)
                    .accessibilityIdentifier(identifier + ".offset")
            } else {
                Text("scheduling.repeated").accessibilityIdentifier(identifier + ".repeated")
                choice(meant[0], later: false)
                choice(meant[1], later: true)
            }
        } else {
            Button { time = PickedTime(wall: suggested) } label: {
                VStack(alignment: .leading) {
                    Text(title).foregroundStyle(.primary)
                    Text("scheduling.timeUnset")
                }
            }
            .accessibilityIdentifier(identifier)
        }
    }

    private func choice(_ instant: Date, later: Bool) -> some View {
        let offset = ScheduleTime.offsetName(instant, in: zone)
        let chosen = time.later == later
        let words: LocalizedStringKey = later ? "scheduling.second \(offset)" : "scheduling.first \(offset)"
        return Button { time.later = later } label: {
            HStack {
                Text(words)
                    .foregroundStyle(.primary)
                Spacer()
                if chosen { Image(systemName: "checkmark").accessibilityHidden(true) }
            }
        }
        .accessibilityAddTraits(chosen ? .isSelected : [])
        .accessibilityIdentifier(identifier + (later ? ".later" : ".earlier"))
    }
}
