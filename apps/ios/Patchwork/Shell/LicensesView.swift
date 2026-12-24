import SwiftUI

/// The licenses the app has to show. The names of the software are the same in every language.
struct LicensesView: View {
    private static let files: [(name: LocalizedStringKey, file: String)] = [
        ("licenses.mapLibre", "maplibre-native"),
        ("licenses.basemaps", "protomaps-basemaps"),
        ("licenses.notoSans", "noto-sans"),
        ("licenses.webRtc", "webrtc"),
    ]

    var body: some View {
        List {
            Text("licenses.mapData")
            Text("licenses.intro")
            ForEach(Self.files, id: \.file) { license in
                NavigationLink { LicenseView(name: license.name, file: license.file) } label: { Text(license.name) }
                    .accessibilityIdentifier("license.\(license.file)")
            }
        }
        .navigationTitle(Text("licenses.title"))
    }
}

private struct LicenseView: View {
    let name: LocalizedStringKey
    let file: String

    var body: some View {
        // One text for each paragraph: the longest file is too tall for a single one.
        List(Array(paragraphs.enumerated()), id: \.offset) { index, text in
            // "# name" starts the part about one piece of software. VoiceOver can jump from heading to heading.
            let heading = text.hasPrefix("# ")
            Text(verbatim: heading ? String(text.dropFirst(2)) : text).font(heading ? .headline : .footnote)
                .listRowSeparator(.hidden)
                .accessibilityAddTraits(heading ? .isHeader : [])
                .accessibilityIdentifier(index == 0 ? "license.text" : "")
        }
        .listStyle(.plain)
        .navigationTitle(Text(name))
        .navigationBarTitleDisplayMode(.inline)
    }

    private var paragraphs: [String] {
        // The map's licenses are in a folder that both native apps use. WebRTC's belongs to this app.
        guard let url = Bundle.main.url(forResource: file, withExtension: "txt", subdirectory: "licenses")
                ?? Bundle.main.url(forResource: file, withExtension: "txt"),
              let text = try? String(contentsOf: url, encoding: .utf8) else { return [] }
        return text.replacingOccurrences(of: "```", with: "").split(separator: #/\n\s*\n/#)
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
    }
}
