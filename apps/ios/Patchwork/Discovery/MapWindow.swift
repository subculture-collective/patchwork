import SwiftUI

/// The drawn map with its credit and zoom buttons, or why there is none.
struct MapWindow: View {
    /// The SDK reports no error for an archive it cannot read.
    private static let limit = Duration.seconds(20)

    let model: MapModel
    /// What VoiceOver says for the map.
    let label: String
    let choose: (MapTarget) -> Void
    @Environment(\.locale) private var locale
    @Environment(\.colorScheme) private var colors

    var body: some View {
        if model.isUnavailable {
            Text("map.unavailable").accessibilityIdentifier("map.unavailable")
        } else if let files = model.files {
            let style = "\(colors == .dark ? "dark" : "light")-\(locale.language.languageCode == .spanish ? "es" : "en")"
            RequestMapView(model: model, files: files, style: style, move: model.move, overlay: model.overlay,
                           label: label, choose: choose)
                .id("\(style) \(model.attempt)")
                .frame(height: 320)
                .overlay { if !model.isDrawn { loading } }
                .listRowInsets(EdgeInsets())
                .task(id: model.isDrawn) {
                    guard !model.isDrawn else { return }
                    try? await Task.sleep(for: Self.limit)
                    if !Task.isCancelled { model.unavailable() }
                }
            if let credit = URL(string: "https://www.openstreetmap.org/copyright") {
                Link(destination: credit) { Text("map.credit").font(.footnote).underline() }
                    .accessibilityIdentifier("map.credit")
            }
            Button("map.zoomIn") { model.zoom(by: 1) }.accessibilityIdentifier("map.zoomIn")
            Button("map.zoomOut") { model.zoom(by: -1) }.accessibilityIdentifier("map.zoomOut")
        } else {
            loading
        }
    }

    private var loading: some View {
        HStack(spacing: 12) {
            ProgressView()
            Text("map.loading")
        }
        .padding(8)
        .background(.background, in: RoundedRectangle(cornerRadius: 8))
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("map.loading")
    }
}

/// What failed on the map, with one button to try all of it again. `answer` says what the server did not send.
struct MapProblems<Answer: View>: View {
    let model: MapModel
    @ViewBuilder let answer: Answer

    var body: some View {
        if model.tilesFailed { Text("map.tilesFailed").accessibilityIdentifier("map.tilesFailed") }
        if model.boundariesFailed { Text("map.boundariesFailed").accessibilityIdentifier("map.boundariesFailed") }
        if model.answerFailed { answer }
        if model.hasProblem {
            Button("map.retry") { model.retry() }.accessibilityIdentifier("map.retry")
        }
    }
}
