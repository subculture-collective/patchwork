import SwiftUI

/// The signed-in person's own outcome for a completed connection. It shows nothing until then. The screen
/// around it covers it in the app switcher.
struct OutcomeSections: View {
    let inbox: InboxModel
    private let completed: Bool
    @State private var model: OutcomeModel
    @Environment(\.locale) private var locale

    init(member: Member, inbox: InboxModel, connection: String) {
        self.inbox = inbox
        completed = inbox.data?.connection(connection)?.status == "completed"
        _model = State(initialValue: OutcomeModel(api: OutcomesAPI(api: member.api), connection: connection))
    }

    var body: some View {
        if completed {
            Section {
                // Said before anything is typed. This row is there in every state, so it carries the read.
                Text("outcomes.readers")
                    .accessibilityIdentifier("outcomes.readers")
                    // Again after "Refresh".
                    .task(id: inbox.restarts) { await model.load() }
                switch model.shown {
                case .loading:
                    ProgressView { Text("outcomes.loading") }
                case .failed(let why):
                    Text(LocalizedStringKey(why)).accessibilityIdentifier("outcomes.error")
                    Button("outcomes.retry") { Task { await model.load() } }
                        .accessibilityIdentifier("outcomes.retry")
                case .form:
                    form
                case .recorded(let feedback):
                    recorded(feedback)
                }
                if let notice = model.notice {
                    Text(LocalizedStringKey(notice)).accessibilityIdentifier("outcomes.notice")
                }
            } header: {
                Text(heading)
            }
            if warns { CrisisSection() }
        }
    }

    private var heading: LocalizedStringKey {
        if case .recorded = model.shown { "outcomes.yours" } else { "outcomes.record" }
    }

    /// The phone lines show beside a safety concern, while it is flagged and afterwards.
    private var warns: Bool {
        switch model.shown {
        case .form: model.draft.unsafe
        case .recorded(let feedback): feedback.unsafe
        default: false
        }
    }

    @ViewBuilder private var form: some View {
        @Bindable var model = model
        Group {
            Text("outcomes.once")
            Picker("outcomes.outcome", selection: $model.draft.outcome) {
                Text("outcomes.chooseOutcome").tag(String?.none)
                ForEach(OutcomeModel.outcomes, id: \.self) {
                    Text(LocalizedStringKey(OutcomeModel.name($0))).tag(String?.some($0))
                }
            }
            .accessibilityIdentifier("outcomes.outcome")
            Picker("outcomes.rating", selection: $model.draft.rating) {
                Text("outcomes.chooseRating").tag(Int?.none)
                ForEach(1...5, id: \.self) { Text("outcomes.ofFive \($0)").tag(Int?.some($0)) }
            }
            .accessibilityIdentifier("outcomes.rating")
            PostTextField(title: "outcomes.comment", text: $model.draft.comment, axis: .vertical)
                .accessibilityIdentifier("outcomes.comment")
            Text("outcomes.commentLimit \(OutcomeModel.maxComment)").font(.footnote)
                .foregroundStyle(.secondary)
            Toggle("outcomes.safety", isOn: $model.draft.unsafe)
                .accessibilityIdentifier("outcomes.safety")
            Text("outcomes.safetyExplained").font(.footnote)
            if model.draft.unsafe {
                Text("outcomes.notEmergency").accessibilityIdentifier("outcomes.notEmergency")
            }
            let send: LocalizedStringKey = model.sending ? "outcomes.saving" : "outcomes.send"
            Button(send) { submit() }
                .accessibilityIdentifier("outcomes.send")
        }
        .disabled(model.sending)
    }

    private func submit() {
        Task {
            if await model.send() { inbox.reload() }
            // The answer can be out of VoiceOver's way.
            guard let notice = model.notice else { return }
            let words = String.LocalizationValue(notice)
            AccessibilityNotification.Announcement(String(localized: LocalizedStringResource(words, locale: locale)))
                .post()
        }
    }

    @ViewBuilder private func recorded(_ feedback: OutcomeFeedback) -> some View {
        LabeledContent("outcomes.outcome") { Text(LocalizedStringKey(OutcomeModel.name(feedback.outcome))) }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("outcomes.recordedOutcome")
        Text("outcomes.ratingIs \(feedback.rating)")
        if let comment = feedback.comment {
            VStack(alignment: .leading, spacing: 4) {
                Text("outcomes.yourComment").font(.subheadline).foregroundStyle(.secondary)
                Text(verbatim: comment)
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("outcomes.recordedComment")
        }
        Text("outcomes.recordedOn \(DiscoveryCopy.time(feedback.submittedAt, locale))")
        if feedback.unsafe {
            Text("outcomes.flagged")
            Text("outcomes.notEmergency")
        }
    }
}
