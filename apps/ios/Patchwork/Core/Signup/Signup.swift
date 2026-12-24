import Foundation
import Observation

/// Holds something private, so printing, logging or dumping it shows nothing of it.
protocol Redacted: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {}

extension Redacted {
    var description: String { "\(Self.self)(redacted)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

/// An invitation as the server takes it: a typed code, or the token inside a shared link.
enum Invite: Equatable, Redacted {
    case code(String), token(String)

    /// Only a link carries a token, so a code is never mistaken for one. Nil when it is neither.
    init?(_ text: String) {
        let value = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if let link = value.firstMatch(of: #/[?&]invite=([A-Za-z0-9_-]{43})(?:[&#]|$)/#) {
            self = .token(String(link.1))
        } else if value.isEmpty || value.utf16.count > 128 || value.contains("://") || value.contains("invite=") {
            return nil
        } else {
            self = .code(value)
        }
    }
}

/// What a person has typed. It lives in memory only and must never be saved, logged or restored.
struct SignupForm: Equatable, Redacted {
    /// The accounts that Patchwork creates all live on this server.
    static let handleSuffix = ".subcult.tv"

    var label = "", email = "", password = "", repeated = "", invite = ""
    var documents = false, adult = false

    var handle: String { label + Self.handleSuffix }
    var trimmedEmail: String { email.trimmingCharacters(in: .whitespacesAndNewlines) }
    var labelIsValid: Bool { label.wholeMatch(of: #/[a-z0-9][a-z0-9-]{1,16}[a-z0-9]/#) != nil }

    var isComplete: Bool {
        labelIsValid && trimmedEmail.utf16.count <= 254 && trimmedEmail.wholeMatch(of: #/[^\s@]+@[^\s@]+/#) != nil
            && 8...256 ~= password.utf16.count && password == repeated
            && !invite.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && documents && adult
    }

    /// Keeps what the server allows, and drops the suffix when someone pastes or fills in the full handle.
    static func label(from text: String) -> String {
        var name = text.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if name.hasSuffix(handleSuffix) { name.removeLast(handleSuffix.count) }
        return String(name.filter { $0.isASCII && ($0.isLowercase || $0.isNumber || $0 == "-") }.prefix(18))
    }
}

/// Why the last attempt created no account, or none that is known of. The value is the text's key.
enum SignupProblem: String {
    case lost = "signup.lost"
    case offline = "signup.offline"
    case maintenance = "member.maintenance"
    case invalid = "signup.invalid"
    case invalidHandle = "signup.invalidHandle"
    case reserved = "signup.reserved"
    case taken = "signup.taken"
    case takenMaybeYours = "signup.takenMaybeYours"
    case invalidCode = "signup.invalidCode"
    case codeMaybeUsed = "signup.codeMaybeUsed"
    case invalidLink = "signup.invalidLink"
    case invalidPassword = "signup.invalidPassword"
    case rateLimited = "signup.rateLimited"
    case linksUnavailable = "signup.linksUnavailable"
    case policyChanged = "signup.policyChanged"
    case refused = "signup.refused"
    case unsupported = "signup.unsupported"
    case failed = "signup.failed"

    /// `unanswered` is a handle whose creation got no answer. A refusal afterwards may be about that very account.
    init(code: String, handle: String, unanswered: String?) {
        switch code {
        case "OFFLINE": self = .offline
        case "MAINTENANCE_MODE_ACTIVE": self = .maintenance
        case "INVALID_SIGNUP_INPUT": self = .invalid
        case "INVALID_HANDLE": self = .invalidHandle
        case "RESERVED_HANDLE": self = .reserved
        case "HANDLE_ALREADY_EXISTS": self = unanswered == handle ? .takenMaybeYours : .taken
        case "INVALID_INVITE_CODE": self = unanswered == nil ? .invalidCode : .codeMaybeUsed
        case "INVALID_SIGNUP_INVITATION": self = .invalidLink
        case "INVALID_PASSWORD": self = .invalidPassword
        case "RATE_LIMITED", "PDS_RATE_LIMITED": self = .rateLimited
        case "SIGNUP_INVITATIONS_UNAVAILABLE", "PDS_INVITE_ISSUANCE_UNAVAILABLE": self = .linksUnavailable
        case "INVALID_POLICY_CONSENT": self = .policyChanged
        case "PDS_SIGNUP_FAILED": self = .refused
        case "CSRF_ORIGIN_INVALID", "UNSUPPORTED_MEDIA_TYPE", "REQUEST_BODY_TOO_LARGE", "MALFORMED_JSON",
             "INVALID_REQUEST", "INSECURE_API": self = .unsupported
        default: self = .failed
        }
    }
}

/// Creates an account, up to handing its handle to the normal sign-in.
@MainActor
@Observable
final class Signup {
    /// `account` means that only signing in is left. `certain` says whether the account is known to exist.
    enum Step { case closed, form, sending, account }

    /// The handle of an account that was created but has not signed in yet. Nothing else is stored.
    static let storageKey = "createdAccountHandle"

    var form = SignupForm()
    private(set) var step: Step
    /// The created account's handle, or one whose creation got no answer.
    private(set) var handle: String?
    private(set) var certain: Bool
    private(set) var problem: SignupProblem?
    private var formIsOpen = false

    private let api: SignupAPI
    private let defaults: UserDefaults

    init(api: SignupAPI, defaults: UserDefaults = .standard) {
        self.api = api
        self.defaults = defaults
        let created = defaults.string(forKey: Self.storageKey)
        handle = created
        certain = created != nil
        step = created == nil ? .closed : .account
    }

    /// Whether the form's screen is open. iOS sets it to false when the person goes back.
    var isOpen: Bool {
        get { formIsOpen }
        set {
            formIsOpen = newValue
            // A request that is under way goes on, and its answer opens the form again if it must.
            guard !newValue, step == .form else { return }
            if handle == nil {
                close()
            } else {
                // The account may exist, so leaving must not hide that.
                clearPasswords()
                step = .account
            }
        }
    }

    func open() {
        guard step == .closed else { return }
        showForm()
    }

    /// Back to the form, but never for an account that is known to exist.
    func tryAgain() {
        guard step == .account, !certain else { return }
        problem = nil
        showForm()
    }

    func clearPasswords() {
        form.password = ""
        form.repeated = ""
    }

    /// Sends the form at most once. Returns the handle to sign in with when the account was created.
    func submit() async -> String? {
        guard let request = prepare() else { return nil }
        finish(request.handle, await api.create(request))
        return certain ? handle : nil
    }

    /// Forgets everything: the person left the form, signed in or chose another account.
    func close() {
        form = SignupForm()
        handle = nil
        certain = false
        problem = nil
        step = .closed
        formIsOpen = false
        defaults.removeObject(forKey: Self.storageKey)
    }

    private func showForm() {
        step = .form
        formIsOpen = true
    }

    /// The request to send, or nil when something is still wrong. Either way the form drops the password.
    private func prepare() -> SignupRequest? {
        guard step == .form else { return nil }
        let filled = form
        clearPasswords()
        problem = nil
        guard filled.isComplete, let invite = Invite(filled.invite) else {
            problem = filled.isComplete ? .invalidLink : .invalid
            return nil
        }
        step = .sending
        return SignupRequest(handle: filled.handle, email: filled.trimmedEmail, password: filled.password, invite: invite)
    }

    private func finish(_ sent: String, _ result: SignupResult) {
        guard step == .sending else { return }
        switch result {
        case .created:
            form = SignupForm()
            handle = sent
            certain = true
            step = .account
            formIsOpen = false
            defaults.set(sent, forKey: Self.storageKey)
        case .refused(let code):
            problem = SignupProblem(code: code, handle: sent, unanswered: handle)
            showForm()
        case .unknown:
            handle = sent
            problem = .lost
            showForm()
        }
    }
}
