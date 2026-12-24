import CoreLocation

/// One approximate reading of the phone's position, taken because the person pressed a button.
/// Nothing here keeps it, and nothing runs in the background.
@MainActor
final class DeviceLocation: NSObject, PositionProvider, CLLocationManagerDelegate {
    private enum Event: Sendable {
        case authorization(CLAuthorizationStatus)
        case fix(latitude: Double, longitude: Double)
        case failed(denied: Bool)
        case timedOut
    }

    private var events: AsyncStream<Event>.Continuation?

    func position() async throws -> GeoPoint {
        // Asked away from the main thread, where this question can stall the screen.
        guard await Task.detached(operation: { CLLocationManager.locationServicesEnabled() }).value else {
            throw LocationProblem.off
        }
        try Task.checkCancellation()
        let (stream, continuation) = AsyncStream.makeStream(of: Event.self)
        events?.finish()
        events = continuation
        let manager = CLLocationManager()
        manager.desiredAccuracy = kCLLocationAccuracyReduced
        var timeout: Task<Void, Never>?
        defer {
            timeout?.cancel()
            manager.stopUpdatingLocation()
            manager.delegate = nil
        }
        // Setting the delegate reports the current permission.
        manager.delegate = self
        for await event in stream {
            switch event {
            case .authorization(.notDetermined):
                manager.requestWhenInUseAuthorization()
            case .authorization(.authorizedWhenInUse), .authorization(.authorizedAlways):
                guard timeout == nil else { break }
                // The time limit starts after the person has answered the permission question.
                timeout = Task {
                    try? await Task.sleep(for: .seconds(15))
                    if !Task.isCancelled { continuation.yield(.timedOut) }
                }
                manager.requestLocation()
            case .authorization(.restricted):
                throw LocationProblem.restricted
            case .authorization:
                throw LocationProblem.denied
            case .fix(let latitude, let longitude):
                return GeoPoint.coarse(latitude: latitude, longitude: longitude)
            case .failed(let denied):
                throw denied ? LocationProblem.denied : LocationProblem.unavailable
            case .timedOut:
                throw LocationProblem.timedOut
            }
        }
        throw CancellationError()
    }

    // Core Location calls back on the thread that made the manager, which is the main one.
    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        MainActor.assumeIsolated { _ = events?.yield(.authorization(status)) }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let point = locations.last?.coordinate else { return }
        let (latitude, longitude) = (point.latitude, point.longitude)
        MainActor.assumeIsolated { _ = events?.yield(.fix(latitude: latitude, longitude: longitude)) }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        let denied = (error as? CLError)?.code == .denied
        MainActor.assumeIsolated { _ = events?.yield(.failed(denied: denied)) }
    }
}

/// Interface tests stand these in for the phone, so that none depends on the permission dialog.
struct RefusedPosition: PositionProvider {
    let problem: LocationProblem
    func position() async throws -> GeoPoint { throw problem }
}

struct FixedPosition: PositionProvider {
    let point: GeoPoint
    func position() async throws -> GeoPoint { point }
}

/// The phone's position, or what an interface test stands in for it.
@MainActor func devicePosition() -> PositionProvider {
    let configuration = AppConfiguration.current
    if let problem = configuration.testLocationProblem { return RefusedPosition(problem: problem) }
    if let point = configuration.testPosition { return FixedPosition(point: point) }
    return DeviceLocation()
}
