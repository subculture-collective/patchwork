import SwiftUI

extension EnvironmentValues {
    /// The screen that shows a question asked from here.
    var safetyHost: SafetyHost {
        get { self[SafetyHostKey.self] }
        set { self[SafetyHostKey.self] = newValue }
    }
}

private struct SafetyHostKey: EnvironmentKey {
    static let defaultValue = SafetyHost.shell
}

/// Reports the post or profile at `uri` and blocks who published it. Never on the member's own.
struct RecordSafety: View {
    let uri: String
    var profile = false
    // Not private: that would make the memberwise initializer private too.
    @Environment(NativeAuth.self) var auth

    var body: some View {
        if let author = SafetyAPI.author(of: uri), author != auth.safety?.did {
            if auth.safety != nil {
                Section {
                    ReportButton(uri: uri, profile: profile)
                    BlockButton(did: author)
                }
            } else if let closed {
                Section { Text(closed).accessibilityIdentifier("safety.signIn") }
            }
        }
    }

    /// Why this person cannot report or block now.
    private var closed: LocalizedStringKey? {
        switch auth.state.phase {
        case .signedOut, .signingIn: profile ? "safety.signInProfile" : "safety.signInPost"
        case .consent: "member.consentRequired"
        case .unavailable: "auth.sessionUnavailable"
        case .checking, .ready: nil
        }
    }
}

struct ReportButton: View {
    let uri: String
    var profile = false
    @Environment(NativeAuth.self) var auth
    @Environment(\.safetyHost) var host

    var body: some View {
        if let safety = auth.safety, let author = SafetyAPI.author(of: uri), author != safety.did {
            let title: LocalizedStringKey = profile ? "safety.reportProfile" : "safety.reportPost"
            Button(title) { safety.startReport(uri, in: host) }
                .accessibilityIdentifier("safety.report")
        }
    }
}

/// `name` is how the screen calls this person, if it does.
struct BlockButton: View {
    let did: String
    var name: String?
    @Environment(NativeAuth.self) var auth
    @Environment(\.safetyHost) var host

    var body: some View {
        if let safety = auth.safety, safety.did != did {
            if safety.blocked.contains(did) {
                Text("safety.isBlocked").accessibilityIdentifier("safety.isBlocked")
            } else {
                Button(role: .destructive) {
                    safety.startBlock(did, name: name, in: host)
                } label: {
                    if let name { Text("safety.blockName \(name)") } else { Text("safety.block") }
                }
                .accessibilityIdentifier("safety.block")
            }
        }
    }
}
