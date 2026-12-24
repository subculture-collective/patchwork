import SwiftUI

/// One conversation: between the two people of a connection, in a group's room, or about a request to join
/// a group.
struct ChatScreen: View {
    @State private var model: ChatModel
    /// The messages whose end is on screen.
    @State private var onScreen: Set<String> = []
    /// The removal or report a question is about.
    @State private var question: Question?
    @State private var visible = false
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.locale) private var locale

    private struct Question {
        let remove: Bool
        let message: ChatMessage
    }
    /// What the wait before marking as read starts over for.
    private struct Looking: Equatable {
        let messages: Set<String>
        let inFront: Bool
    }

    init(member: Member, target: ChatTarget) {
        _model = State(initialValue: ChatModel(api: ChatAPI(api: member.api, did: member.did), target: target))
    }

    /// A screen out of sight, or behind the app switcher, neither reads nor marks as read.
    private var reading: Int? { visible && scenePhase == .active ? model.restarts : nil }

    var body: some View {
        ScrollViewReader { scroll in
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    if model.loading { ProgressView { Text("chat.loading") } }
                    if let failure = model.loadFailure {
                        Text(LocalizedStringKey(failure)).accessibilityIdentifier("chat.error")
                    }
                    if model.conversation != nil { history }
                    // Beside the field, which is where the person is while they write.
                    freshness
                    if model.conversation != nil { composer.id("end") }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding()
            }
            .coordinateSpace(.named("chat"))
            .scrollDismissesKeyboard(.interactively)
            .onChange(of: model.conversation == nil) { _, none in
                guard !none else {
                    onScreen = []
                    return
                }
                if let unread = model.firstUnread {
                    scroll.scrollTo(unread, anchor: .top)
                } else {
                    scroll.scrollTo("end", anchor: .bottom)
                }
            }
            .onChange(of: model.sentCount) { scroll.scrollTo("end", anchor: .bottom) }
        }
        .navigationTitle(Text("chat.messages"))
        .navigationBarTitleDisplayMode(.inline)
        .coveredInAppSwitcher(typed: !model.draft.isEmpty || model.sending)
        .onAppear { visible = true }
        // Another tab keeps what was read and typed. A screen that is popped takes its model with it.
        .onDisappear {
            visible = false
            question = nil
        }
        // Reading stops with the task: when this screen is out of sight, or the app is no longer in front.
        .task(id: reading) {
            if reading != nil { await model.watch() }
        }
        .task(id: Looking(messages: onScreen, inFront: reading != nil)) {
            guard reading != nil, !onScreen.isEmpty else { return }
            do { try await Task.sleep(for: .seconds(2)) } catch { return }
            // Not tied to this task: scrolling on must not cancel the request.
            let seen = onScreen
            Task { await model.saw(seen) }
        }
        .onChange(of: model.notice) { _, notice in
            guard let notice else { return }
            announce(String.LocalizationValue(notice.key))
        }
        .onChange(of: model.arrived) { before, count in
            if count > before { announce("chat.arrived \(count)") }
        }
        .alert(Text(title), isPresented: asking, presenting: question) { question in
            let yes: LocalizedStringKey = question.remove ? "chat.remove" : "chat.report"
            Button(yes, role: question.remove ? .destructive : nil) {
                Task {
                    if question.remove {
                        await model.remove(question.message)
                    } else {
                        await model.report(question.message)
                    }
                }
            }
            Button("inbox.goBack", role: .cancel) {}
        } message: { question in
            let explained: LocalizedStringKey = question.remove ? "chat.removeExplained" : "chat.reportExplained"
            Text(explained)
        }
    }

    private var title: LocalizedStringKey {
        question?.remove == false ? "chat.reportQuestion" : "chat.removeQuestion"
    }

    /// A question left open goes away when its message is no longer there.
    private var asking: Binding<Bool> {
        Binding {
            guard let question else { return false }
            return model.messages.contains { $0.id == question.message.id && $0.text != nil }
        } set: {
            if !$0 { question = nil }
        }
    }

    private func announce(_ words: String.LocalizationValue) {
        AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale)))
            .post()
    }

    @ViewBuilder private var freshness: some View {
        if model.stale { Text("chat.stale").accessibilityIdentifier("chat.stale") }
        if model.paused { Text("inbox.paused").accessibilityIdentifier("chat.paused") }
        Button("inbox.refresh") { model.reload() }
            .disabled(model.sending || model.changing)
            .accessibilityIdentifier("chat.refresh")
    }

    /// A handle, or what is shown for an account without one.
    private func person(_ did: String) -> Text {
        model.handle(of: did).map { Text(verbatim: $0) } ?? Text("chat.account \(shortDID(did))")
    }

    private var heading: Text {
        if model.kind == .direct, let other = model.conversation?.counterpartDid {
            return Text("chat.with \(person(other))")
        }
        return Text(verbatim: model.conversation?.title ?? "")
    }

    /// Who besides the two people of a connection can read, said where a message is written.
    private var readers: LocalizedStringKey? {
        switch model.kind {
        case .room: "chat.roomReaders"
        case .application: "groups.joinPrivacy"
        case .direct, nil: nil
        }
    }

    @ViewBuilder private var history: some View {
        heading
            .font(.title2).accessibilityAddTraits(.isHeader)
            .accessibilityIdentifier("chat.title")
        if model.kind == .room { Text("chat.room").accessibilityIdentifier("chat.kind") }
        if model.kind == .application { Text("chat.application").accessibilityIdentifier("chat.kind") }
        let kept: LocalizedStringKey = model.kind == .application ? "chat.applicationTrust" : "chat.trust"
        Text(kept).font(.footnote)
        if let other = model.conversation?.counterpartDid { BlockButton(did: other, name: model.handle(of: other)) }
        if model.older != nil {
            if model.loadingOlder {
                ProgressView { Text("chat.loading") }
            } else {
                Button("chat.older") { Task { await model.loadOlder() } }
                    .accessibilityIdentifier("chat.older")
            }
        }
        if model.olderFailed { Text("chat.olderFailed") }
        if model.messages.isEmpty { Text("chat.none").accessibilityIdentifier("chat.none") }
        ForEach(model.messages) { row($0) }
        if model.arrived > 0 { Text("chat.arrived \(model.arrived)").accessibilityIdentifier("chat.arrived") }
    }

    private func row(_ message: ChatMessage) -> some View {
        let own = model.own(message)
        // The server no longer names someone who closed their account.
        let sender = own ? Text("chat.you") : message.authorDid.map { person($0) } ?? Text("chat.someone")
        let receipt: LocalizedStringKey = model.kind == .direct ? "chat.read" : "chat.readAll"
        let time = DiscoveryCopy.time(message.createdAt, locale)
        return VStack(alignment: .leading, spacing: 6) {
            VStack(alignment: .leading, spacing: 4) {
                sender.font(.headline)
                if let text = message.text {
                    Text(verbatim: text)
                } else {
                    let why: LocalizedStringKey = message.removed ? "chat.messageRemoved" : "chat.unknownMessage"
                    Text(why).italic()
                }
                time.font(.footnote)
                if own, message.deliveryState == "read" { Text(receipt).font(.footnote) }
                if own, message.deliveryState == "delivered" { Text("chat.delivered").font(.footnote) }
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("chat.entry")
            if message.text != nil {
                if own {
                    Button("chat.remove", role: .destructive) { question = Question(remove: true, message: message) }
                        .disabled(model.sending || model.changing)
                        .accessibilityLabel(Text("chat.removeFor \(time)"))
                        .accessibilityIdentifier("chat.remove")
                } else {
                    Button("chat.report") { question = Question(remove: false, message: message) }
                        .disabled(model.sending || model.changing)
                        .accessibilityLabel(Text("chat.reportFor \(sender) \(time)"))
                        .accessibilityIdentifier("chat.report")
                }
            }
            if let notice = model.notice, notice.message == message.id {
                Text(LocalizedStringKey(notice.key)).accessibilityIdentifier("chat.changeNotice")
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.quaternary, in: RoundedRectangle(cornerRadius: 12))
        // Its end being inside the scrolled area is what counts as having been on screen.
        .onGeometryChange(for: Bool.self) { proxy in
            guard let area = proxy.bounds(of: .named("chat")) else { return false }
            return area.minY < proxy.size.height && proxy.size.height <= area.maxY
        } action: { shown in
            if shown { onScreen.insert(message.id) } else { onScreen.remove(message.id) }
        }
        .id(message.id)
    }

    private var composer: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let readers { Text(readers).accessibilityIdentifier("chat.readers") }
            Text("chat.readable").accessibilityIdentifier("chat.readable")
            PostTextField(title: "chat.message", identifier: "chat.message",
                          text: Binding { model.draft } set: { model.draft = $0 }, axis: .vertical)
                .textFieldStyle(.roundedBorder)
                .disabled(model.sending)
            Text("chat.characters \(model.text.utf16.count)")
                .font(.footnote)
                .foregroundStyle(model.text.utf16.count > ChatModel.messageLimit ? Color.red : Color.secondary)
            if model.sending { ProgressView { Text("chat.sending") } }
            if let notice = model.notice, notice.message == nil {
                Text(LocalizedStringKey(notice.key)).accessibilityIdentifier("chat.notice")
            }
            let send: LocalizedStringKey = model.unconfirmed ? "chat.retry" : "chat.send"
            Button(send) { Task { await model.send() } }
                .buttonStyle(.borderedProminent)
                .disabled(!model.canSend)
                .accessibilityIdentifier("chat.send")
        }
    }
}
