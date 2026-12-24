import Foundation
import Observation

private struct VolunteerDeletion: Encodable {
    let uri, expectedCid: String
}

private struct VolunteerPage: Decodable {
    struct Volunteer: Decodable { let uri, authorDid: String }
    let results: [Volunteer]
    let hasNextPage: Bool
}

/// The signed-in person's volunteer profile, for their screen only. What was typed lives only here.
@MainActor @Observable
final class VolunteerProfileModel {
    /// Nil until the server has answered.
    private(set) var form: VolunteerForm?
    private(set) var busy = false
    private(set) var problems: Set<VolunteerField> = []
    /// The catalog key that says what happened.
    private(set) var notice: String?
    /// Why the last step failed.
    private(set) var failure: String?
    /// The server's profile is no longer the one that was edited, and the person has not decided yet.
    private(set) var conflicted = false
    /// The server's profile, once it was read after a conflict.
    private(set) var theirs: SavedVolunteerProfile?
    private(set) var areaUnknown = false
    var areaSearch = "" {
        didSet { areaUnknown = false }
    }
    private var saved: SavedVolunteerProfile?
    /// What the form held when it was last loaded or saved.
    private var base = VolunteerForm()
    /// The key of the change that has no answer yet.
    @ObservationIgnored private var attempt: (change: Data, key: String)?
    private let api: MemberAPI
    private let did: String
    /// Where the public ZIP and county files are.
    private let geography: URL

    private static let path = "/at/volunteer-profile"
    /// Refusals that mean the server's profile is not the one on screen.
    private static let conflicts: Set<String> = ["REVISION_CONFLICT", "NOT_FOUND", "IDEMPOTENCY_KEY_REUSED"]

    init(api: MemberAPI, did: String, geography: URL) {
        self.api = api
        self.did = did
        self.geography = geography
    }

    var published: Bool { saved != nil }

    var unsaved: Bool { form.map { $0 != base } ?? false }

    /// The server's version of the form, after a conflict.
    var serverForm: VolunteerForm? { theirs.map(VolunteerForm.init) }

    /// The fields on screen that were changed somewhere else.
    var changed: [VolunteerField] {
        guard let server = serverForm else { return [] }
        return VolunteerField.values.filter { !base.matches(server, in: $0) }
    }

    /// Whether the person also typed something else into a field that was changed somewhere else.
    func edited(_ field: VolunteerField) -> Bool {
        guard let form, let server = serverForm else { return false }
        return !form.matches(base, in: field) && !form.matches(server, in: field)
    }

    var failureMessage: String? {
        guard let failure else { return nil }
        return switch failure {
        case "SUBMISSION_REVIEW_REQUIRED", "CONTENT_REVIEW_REQUIRED", "SENSITIVE_DATA_REVIEW": "profile.error.held"
        case "EMERGENCY_INTENT_REVIEW": "profile.error.emergency"
        case "US_LOCATION_REQUIRED": "profile.error.usOnly"
        case "SUBMISSION_TOO_LONG": "profile.error.tooLong"
        case "SUBMISSION_SAFETY_UNAVAILABLE": "profile.error.safetyUnavailable"
        case "INVALID_COMMAND": "profile.error.rejected"
        case "OFFLINE": "member.offline"
        case "MAINTENANCE_MODE_ACTIVE": "member.maintenance"
        case "SESSION_EXPIRED": "auth.expired"
        default: "member.failed"
        }
    }

    func edit(_ form: VolunteerForm) {
        guard !busy, form != self.form else { return }
        self.form = form
        problems = []
        notice = nil
        areaUnknown = false
    }

    func load() async {
        guard form == nil, begin() else { return }
        defer { busy = false }
        do { show(try await findOwn()) } catch { fail(error) }
    }

    /// Takes a public ZIP or county point for what was typed. The phone's position is never read.
    func useArea() async {
        let search = areaSearch.trimmingCharacters(in: .whitespacesAndNewlines)
        guard form != nil, !search.isEmpty, begin() else { return }
        // The files are large, so they are read away from the screen.
        let directory = geography
        let found = await Task.detached { try? PublicGeography(directory: directory).area(search) }.value
        busy = false
        guard var next = form else { return }
        guard let found else {
            areaUnknown = true
            return
        }
        next.area.label = found.label
        next.area.point = .init(latitude: found.point.latitude, longitude: found.point.longitude)
        next.area.precision = String(Int(min(50, max(1, found.point.radiusKm.rounded(.up)))))
        areaSearch = ""
        edit(next)
    }

    func removeArea() {
        guard var next = form else { return }
        next.area = .init()
        edit(next)
    }

    func save() async {
        guard let typed = form, !conflicted, !busy else { return }
        problems = typed.problems
        guard problems.isEmpty else {
            notice = nil
            failure = nil
            return
        }
        guard begin() else { return }
        defer { busy = false }
        let body = typed.request(over: saved)
        let creating = saved == nil
        do {
            // A profile published since this screen opened would otherwise become a second one.
            if creating, let other = try await findOwn() {
                if other.record == body.profile && other.privateProfile == body.privateProfile {
                    // It is what was just sent: the answer to an earlier attempt was lost.
                    show(other)
                    notice = "profile.published"
                } else {
                    conflicted = true
                    theirs = other
                    attempt = nil
                }
                return
            }
            let answer: SavedVolunteerProfile = try await api.send(
                creating ? "POST" : "PUT", Self.path, body: body, idempotencyKey: key(for: body))
            show(answer)
            notice = creating ? "profile.published" : "profile.updated"
        } catch {
            await refused(error)
        }
    }

    func delete() async {
        guard let saved, !conflicted, begin() else { return }
        defer { busy = false }
        let body = VolunteerDeletion(uri: saved.uri, expectedCid: saved.cid)
        do {
            let _: NoAnswer = try await api.send("DELETE", Self.path, body: body, idempotencyKey: key(for: body))
            show(nil)
            notice = "profile.deleted"
        } catch {
            await refused(error)
        }
    }

    /// Reads the server's version again after a conflict, when the first read failed.
    func compare() async {
        guard conflicted, begin() else { return }
        defer { busy = false }
        await readTheirs()
    }

    /// Replaces what is on screen with the server's version.
    func useTheirs() {
        guard !busy, let theirs else { return }
        show(theirs)
    }

    /// Keeps what the person changed, and takes the rest from the server. Nothing is sent until they save.
    func keepMine() {
        guard !busy, let theirs, var mine = form else { return }
        let server = VolunteerForm(theirs)
        for field in VolunteerField.values where mine.matches(base, in: field) {
            mine.take(field, from: server)
        }
        saved = theirs
        base = server
        form = mine
        conflicted = false
        self.theirs = nil
        failure = nil
        notice = nil
    }

    private func show(_ profile: SavedVolunteerProfile?) {
        saved = profile
        base = profile.map(VolunteerForm.init) ?? VolunteerForm()
        form = base
        conflicted = false
        theirs = nil
        problems = []
        areaUnknown = false
        attempt = nil
    }

    private func refused(_ error: Error) async {
        guard let code = (error as? RequestFailure)?.code, Self.conflicts.contains(code) else {
            fail(error)
            return
        }
        conflicted = true
        theirs = nil
        attempt = nil
        await readTheirs()
    }

    private func readTheirs() async {
        do {
            var current: SavedVolunteerProfile?
            if let uri = saved?.uri { current = try await read(uri) }
            if current == nil { current = try await findOwn() }
            if let current {
                theirs = current
            } else {
                // It was deleted. What was typed stays, and can be published again.
                saved = nil
                base = VolunteerForm()
                conflicted = false
                notice = "profile.removed"
            }
        } catch {
            fail(error)
        }
    }

    private func read(_ uri: String) async throws -> SavedVolunteerProfile? {
        do {
            return try await api.get(Self.path, query: [URLQueryItem(name: "uri", value: uri)])
        } catch let failure as RequestFailure where failure.code == "NOT_FOUND" {
            return nil
        }
    }

    /// The server reads a profile only by its address, so this looks for the person's own in the public list.
    private func findOwn() async throws -> SavedVolunteerProfile? {
        for page in 1...200 {
            let list: VolunteerPage = try await api.get("/query/volunteers", query: [
                URLQueryItem(name: "page", value: String(page)), URLQueryItem(name: "pageSize", value: "50")])
            for volunteer in list.results where volunteer.authorDid == did {
                if let own = try await read(volunteer.uri) { return own }
            }
            if !list.hasNextPage { return nil }
        }
        // Never say there is no profile without having looked at all of them.
        throw RequestFailure(code: "INVALID_RESPONSE")
    }

    /// The same change keeps its key, so that the server applies it once.
    private func key(for body: some Encodable) -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        let change = (try? encoder.encode(body)) ?? Data()
        if let attempt, attempt.change == change { return attempt.key }
        let key = UUID().uuidString
        attempt = (change, key)
        return key
    }

    private func begin() -> Bool {
        guard !busy else { return false }
        busy = true
        problems = []
        notice = nil
        failure = nil
        return true
    }

    private func fail(_ error: Error) {
        if error is CancellationError { return }
        failure = (error as? RequestFailure)?.code ?? "REQUEST_FAILED"
    }
}
