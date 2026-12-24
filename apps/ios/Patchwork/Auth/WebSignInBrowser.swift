import AuthenticationServices
import UIKit

/// The system's sign-in sheet. It belongs to this app alone, so no other app can receive or fake
/// the answer, and the callback scheme is not registered in Info.plist.
@MainActor
final class WebSignInBrowser: NSObject, SignInBrowser, ASWebAuthenticationPresentationContextProviding {
    private var current: ASWebAuthenticationSession?

    func open(_ page: URL, callbackScheme: String) async throws -> URL {
        defer { current = nil }
        return try await withCheckedThrowingContinuation { continuation in
            let answer = Answer(continuation)
            let session = ASWebAuthenticationSession(url: page, callbackURLScheme: callbackScheme) { url, error in
                if let url {
                    answer.give(.success(url))
                } else {
                    let closed = (error as? ASWebAuthenticationSessionError)?.code == .canceledLogin
                    answer.give(.failure(RequestFailure(code: closed ? "SIGN_IN_CANCELLED" : "SIGN_IN_INTERRUPTED")))
                }
            }
            session.presentationContextProvider = self
            // Without this, the provider would stay signed in inside the browser. After "Sign out or
            // change account", the next person could then get this person's account without a password.
            session.prefersEphemeralWebBrowserSession = true
            current = session
            if !session.start() { answer.give(.failure(RequestFailure(code: "SIGN_IN_INTERRUPTED"))) }
        }
    }

    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        return scenes.compactMap(\.keyWindow).first ?? ASPresentationAnchor()
    }
}

/// Keeps the first answer only: a sheet that cannot start may or may not call its completion handler too.
private final class Answer {
    private var continuation: CheckedContinuation<URL, Error>?

    init(_ continuation: CheckedContinuation<URL, Error>) { self.continuation = continuation }

    func give(_ result: Result<URL, Error>) {
        continuation?.resume(with: result)
        continuation = nil
    }
}
