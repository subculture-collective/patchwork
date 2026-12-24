import Foundation

struct AppConfiguration {
    let environment: String
    let apiBaseURL: URL
    /// The web app of the same environment, for the links that people share.
    let webOrigin: URL
    let version: String
    /// Nil in a build without push notifications.
    let pushEnvironment: PushEnvironment?

    /// Interface tests name a refusal here instead of driving the system's permission dialog.
    var testLocationProblem: LocationProblem? {
        environment == "development"
            ? UserDefaults.standard.string(forKey: "PatchworkLocationProblem").flatMap(LocationProblem.init(rawValue:))
            : nil
    }

    /// And the phone's position here, as `latitude,longitude`, for a journey that needs one.
    var testPosition: GeoPoint? {
        guard environment == "development", let value = UserDefaults.standard.string(forKey: "PatchworkPosition")
        else { return nil }
        let parts = value.split(separator: ",").compactMap { Double($0) }
        return parts.count == 2 ? GeoPoint.coarse(latitude: parts[0], longitude: parts[1]) : nil
    }

    /// And a file here, which **Choose a PDF or image file** then takes instead of opening the system's picker.
    var testChosenFile: String? {
        environment == "development" ? UserDefaults.standard.string(forKey: "PatchworkChosenFile") : nil
    }

    /// Interface tests name a refusal of the camera here, which a simulator does not have.
    var testCameraProblem: CameraProblem? {
        environment == "development"
            ? UserDefaults.standard.string(forKey: "PatchworkCameraProblem").flatMap(CameraProblem.init(rawValue:))
            : nil
    }

    /// Interface tests that are about another tab name it here, so that they start on it.
    var testStartTab: String? {
        environment == "development" ? UserDefaults.standard.string(forKey: "PatchworkStartTab") : nil
    }

    /// And a link that the app is opened with here, because a test build has no website of its own.
    var testLink: URL? {
        environment == "development" ? UserDefaults.standard.string(forKey: "PatchworkLink").flatMap(URL.init(string:)) : nil
    }

    /// And the ID of a notification whose tap started the app.
    var testTappedNotification: String? {
        environment == "development" ? UserDefaults.standard.string(forKey: "PatchworkTappedNotification") : nil
    }

    static var current: AppConfiguration {
        let bundle = Bundle.main
        guard let environment = bundle.object(forInfoDictionaryKey: "PatchworkEnvironment") as? String,
              let api = address(testAddress("PatchworkAPIBaseURL", in: environment)
                ?? bundle.object(forInfoDictionaryKey: "PatchworkAPIBaseURL") as? String, in: environment),
              let web = address(testAddress("PatchworkWebOrigin", in: environment)
                ?? bundle.object(forInfoDictionaryKey: "PatchworkWebOrigin") as? String, in: environment) else {
            preconditionFailure("Missing or invalid Patchwork build configuration")
        }
        let version = bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0.1.0"
        let build = bundle.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "1"
        return AppConfiguration(environment: environment, apiBaseURL: api, webOrigin: web,
                                version: "\(version) (\(build))",
                                pushEnvironment: (bundle.object(forInfoDictionaryKey: "PatchworkPushEnvironment") as? String)
                                    .flatMap(PushEnvironment.init(entitlement:)))
    }

    private static func address(_ value: String?, in environment: String) -> URL? {
        guard let value, let url = URL(string: value), let scheme = url.scheme,
              ["http", "https"].contains(scheme), url.host != nil,
              environment != "release" || scheme == "https" else { return nil }
        return url
    }

    /// Interface tests start a development build against their own loopback server.
    private static func testAddress(_ name: String, in environment: String) -> String? {
        environment == "development" ? UserDefaults.standard.string(forKey: name) : nil
    }
}
