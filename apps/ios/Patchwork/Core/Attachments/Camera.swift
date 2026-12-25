import Foundation

/// Why the camera cannot be used.
enum CameraProblem: String {
    case denied, restricted, missing
}

/// Whether the camera was open when the app stopped. A photo is only ever in memory, so it went with
/// the app. Only the fact that there was one to lose is written down, so that the app can say so.
struct CameraNote {
    static let onThisPhone = CameraNote(defaults: .standard)

    let defaults: UserDefaults

    private static let open = "PatchworkCameraOpen", lost = "PatchworkPhotoLost"

    func opened() { defaults.set(true, forKey: Self.open) }

    /// The camera closed while the app was running, with a photo or without.
    func closed() { defaults.removeObject(forKey: Self.open) }

    /// Call once when the app starts, before the camera can be opened.
    func launched() {
        guard defaults.bool(forKey: Self.open) else { return }
        closed()
        defaults.set(true, forKey: Self.lost)
    }

    /// True once after a start that followed a lost photo.
    func takeLost() -> Bool {
        defer { defaults.removeObject(forKey: Self.lost) }
        return defaults.bool(forKey: Self.lost)
    }
}
