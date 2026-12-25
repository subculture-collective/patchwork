import SwiftUI

/// The optional request link of a new group or room, chosen only from what the server lists, with who has to be
/// able to see it.
struct LinkedRequestPicker: View {
    let requests: LinkableRequests
    @Binding var link: String
    let retry: () async -> Void

    var body: some View {
        Text("groups.linkedHelp").font(.footnote)
        switch requests {
        case .loading:
            Text("groups.linkableLoading")
        case .failed:
            Text("groups.linkableFailed").accessibilityIdentifier("groups.linkable.failed")
            Button("groups.linkableRetry") { Task { await retry() } }
                .accessibilityIdentifier("groups.linkable.retry")
        case .listed(let listed):
            Picker("groups.linkedRequest", selection: $link) {
                Text("groups.notLinked").tag("")
                ForEach(listed) { request in label(request).tag(request.uri) }
            }
            .accessibilityIdentifier("groups.linkedRequest")
        }
    }

    private func label(_ request: LinkableRequest) -> Text {
        let title = request.title.map { Text(verbatim: $0) } ?? Text("groups.untitledRequest")
        return switch request.role {
        case "requester": Text("groups.requestRole \(title) \(Text("groups.yourRequest"))")
        case "helper": Text("groups.requestRole \(title) \(Text("groups.helping"))")
        default: title
        }
    }
}
