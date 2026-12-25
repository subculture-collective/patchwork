import CoreLocation

/// The phone's exact position, only while someone listens. It never asks for the last position the phone knew, and
/// iOS stops it when the app leaves the front, because the app has no permission for the background.
@MainActor
final class PhonePositions: NSObject, PositionSource, CLLocationManagerDelegate {
    /// The entry in Info.plist with the reason that iOS shows.
    static let purpose = "ExactLocationExchange"

    private let manager: CLLocationManager
    private var answered: (@MainActor () -> Void)?
    private var listener: (found: @MainActor (Position) -> Void, changed: @MainActor () -> Void)?

    init(manager: CLLocationManager = CLLocationManager()) {
        self.manager = manager
        super.init()
        manager.desiredAccuracy = kCLLocationAccuracyBest
        // Otherwise iOS may stop, and not start again, for a person who stands still and waits.
        manager.pausesLocationUpdatesAutomatically = false
        manager.delegate = self
    }

    var allowed: PositionPermission {
        switch manager.authorizationStatus {
        case .notDetermined: .undecided
        case .denied, .restricted: .refused
        default: manager.accuracyAuthorization == .fullAccuracy ? .exact : .approximate
        }
    }

    func askForPermission(_ answered: @escaping @MainActor () -> Void) {
        self.answered = answered
        manager.requestWhenInUseAuthorization()
    }

    func askForExactness(_ answered: @escaping @MainActor () -> Void) {
        // An error says only that the person was not asked. What is allowed says the rest.
        manager.requestTemporaryFullAccuracyAuthorization(withPurposeKey: Self.purpose) { _ in
            Task { @MainActor in answered() }
        }
    }

    func isSwitchedOff(_ answer: @escaping @MainActor (Bool) -> Void) {
        // Asked away from the main thread, where this question can stall the screen.
        Task { answer(await Task.detached { !CLLocationManager.locationServicesEnabled() }.value) }
    }

    func listen(found: @escaping @MainActor (Position) -> Void, changed: @escaping @MainActor () -> Void) -> @MainActor () -> Void {
        listener = (found, changed)
        manager.startUpdatingLocation()
        return { [self] in
            listener = nil
            manager.stopUpdatingLocation()
        }
    }

    // Core Location calls back on the thread that made the manager, which is the main one.
    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        MainActor.assumeIsolated {
            listener?.changed()
            // It also says so once at the start, before the person has answered.
            guard allowed != .undecided, let answered else { return }
            self.answered = nil
            answered()
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let newest = locations.last else { return }
        let position = Position(latitude: newest.coordinate.latitude, longitude: newest.coordinate.longitude,
                                accuracy: newest.horizontalAccuracy < 0 ? nil : newest.horizontalAccuracy,
                                age: .seconds(-newest.timestamp.timeIntervalSinceNow), time: newest.timestamp)
        MainActor.assumeIsolated { listener?.found(position) }
    }

    /// The phone goes on looking after most errors. A refusal shows in what is allowed.
    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        MainActor.assumeIsolated { listener?.changed() }
    }
}
