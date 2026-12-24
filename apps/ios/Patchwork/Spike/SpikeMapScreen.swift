#if DEBUG
import MapLibre
import SwiftUI

/// Throwaway code for #252: one map, started only by its test through launch arguments.
struct SpikeMapScreen: View {
    let base: String
    @State private var status = "starting"
    private let credit = ["© OpenStreetMap contributors", "Protomaps", "Boundaries: US Census Bureau, 2020"].joined(separator: " · ")

    var body: some View {
        VStack(spacing: 2) {
            SpikeMap(base: base, status: $status)
            Text(credit).font(.caption2)
            Text(status).font(.system(size: 6)).lineLimit(3).accessibilityIdentifier("spike.status")
        }
    }
}

private struct SpikeMap: UIViewRepresentable {
    let base: String
    @Binding var status: String

    func makeCoordinator() -> Watcher { Watcher(status: $status) }

    func makeUIView(context: Context) -> MLNMapView {
        let options = UserDefaults.standard
        let name = options.string(forKey: "spikeStyle") ?? "spike-base"
        let file = Bundle.main.url(forResource: name, withExtension: "json")!
        let json = try! String(contentsOf: file, encoding: .utf8)
            .replacingOccurrences(of: "__BASE__", with: base)
            .replacingOccurrences(of: "__STATE__", with: options.string(forKey: "spikeState") ?? "17")
        context.coordinator.before = Watcher.footprint()
        let view = MLNMapView(frame: .zero, styleJSON: json)
        view.delegate = context.coordinator
        let zoom = options.object(forKey: "spikeZoom") == nil ? 9.6 : options.double(forKey: "spikeZoom")
        let center = options.string(forKey: "spikeState") == "48"
            ? CLLocationCoordinate2D(latitude: 29.76, longitude: -95.37) : CLLocationCoordinate2D(latitude: 41.88, longitude: -87.70)
        view.setCenter(center, zoomLevel: zoom, animated: false)
        return view
    }

    func updateUIView(_ view: MLNMapView, context: Context) {}
}

private final class Watcher: NSObject, MLNMapViewDelegate {
    @Binding var status: String
    var before = 0
    private let started = Date()
    private var tiles: [String: Int] = [:]
    private var failure = "none"

    init(status: Binding<String>) { _status = status }

    static func footprint() -> Int {
        var info = task_vm_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<natural_t>.size)
        let result = withUnsafeMutablePointer(to: &info) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) {
                task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count)
            }
        }
        return result == KERN_SUCCESS ? Int(info.phys_footprint) / 1_048_576 : -1
    }

    func mapViewDidFailLoadingMap(_ mapView: MLNMapView, withError error: Error) { failure = error.localizedDescription }

    func mapView(_ mapView: MLNMapView, tileDidTriggerAction operation: MLNTileOperation, x: Int, y: Int, z: Int,
                 wrap: Int, overscaledZ: Int, sourceID: String) {
        DispatchQueue.main.async { self.tiles["\(sourceID):\(operation.rawValue)", default: 0] += 1 }
    }

    func mapViewDidBecomeIdle(_ mapView: MLNMapView) {
        let seconds = Date().timeIntervalSince(started)
        func drawn(_ layer: String) -> Int { mapView.visibleFeatures(in: mapView.bounds, styleLayerIdentifiers: [layer]).count }
        let tapped = mapView.convert(CLLocationCoordinate2D(latitude: 41.78236, longitude: -87.60027), toPointTo: mapView)
        let zip = mapView.visibleFeatures(at: tapped, styleLayerIdentifiers: ["zip-fill"]).compactMap { $0.attribute(forKey: "id") as? String }
        let credits = mapView.style?.sources.compactMap { ($0 as? MLNTileSource)?.attributionInfos.map(\.title.string).joined(separator: "|") } ?? []
        let report: [String: Any] = [
            "idleSeconds": (seconds * 10).rounded() / 10, "footprintMB": Self.footprint(), "beforeMB": before,
            "water": drawn("water"), "places": drawn("places_locality"), "zipLines": drawn("zip-line"), "zipCounts": drawn("zip-count"),
            "counties": drawn("county-fill"), "states": drawn("state-fill"), "resources": drawn("resource-pin"),
            "tapped": zip, "credits": credits, "tiles": tiles, "failure": failure,
            "metersPerPoint": mapView.metersPerPoint(atLatitude: 41.88),
            "accessibilityElements": mapView.accessibilityElementCount(),
        ]
        let data = try! JSONSerialization.data(withJSONObject: report, options: [.sortedKeys])
        status = "idle " + String(decoding: data, as: UTF8.self)
    }
}
#endif
