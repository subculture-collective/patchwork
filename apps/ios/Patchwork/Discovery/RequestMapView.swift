import MapLibre
import SwiftUI

/// What was tapped on the map: a counted area, or the pin with this ID.
enum MapTarget {
    case area(MapLevel, String), pin(String)
}

/// The drawn map, for requests and for places. VoiceOver sees one element with `label`; the buttons and the list beside it do everything
/// a gesture does.
struct RequestMapView: UIViewRepresentable {
    let model: MapModel
    let files: MapFiles
    /// The appearance and the language of a style file, such as `dark-es`.
    let style: String
    let move: MapMove?
    let overlay: MapOverlay?
    let label: String
    let choose: (MapTarget) -> Void

    func makeCoordinator() -> MapHolder { MapHolder(model: model, files: files, style: style) }

    func makeUIView(context: Context) -> UIView { context.coordinator.frame }

    func updateUIView(_ view: UIView, context: Context) {
        context.coordinator.frame.accessibilityLabel = label
        context.coordinator.choose = choose
        context.coordinator.move(move)
        context.coordinator.draw(overlay)
    }

    static func dismantleUIView(_ view: UIView, coordinator: MapHolder) { coordinator.close() }
}

/// Tells when it has a new size.
private final class MapFrame: UIView {
    var laidOut: () -> Void = {}
    private var size = CGSize.zero

    override func layoutSubviews() {
        super.layoutSubviews()
        guard !bounds.isEmpty, bounds.size != size else { return }
        size = bounds.size
        laidOut()
    }
}

/// One map view, from its creation until it leaves the screen.
@MainActor
final class MapHolder: NSObject, @preconcurrency MLNMapViewDelegate {
    private static let firstLabel = "water_waterway_label"

    let frame: UIView
    var choose: (MapTarget) -> Void = { _ in }

    private let model: MapModel
    private let files: MapFiles
    private var map: MLNMapView?
    private var colors: [String: String] = [:]
    private var style: MLNStyle?
    private var isReady = false
    private var isClosed = false
    private var nextMove: MapMove?
    private var next: MapOverlay?
    private var shown: MapOverlay?
    private var added: Set<String> = []

    init(model: MapModel, files: MapFiles, style name: String) {
        self.model = model
        self.files = files
        let frame = MapFrame()
        self.frame = frame
        super.init()
        // One element: the SDK's own ones speak only of its buttons.
        frame.isAccessibilityElement = true
        frame.accessibilityTraits = .image
        frame.accessibilityIdentifier = "map.view"

        func asset(_ name: String) -> Data? {
            Bundle.main.url(forResource: name, withExtension: "json", subdirectory: "map").flatMap { try? Data(contentsOf: $0) }
        }
        guard let style = asset("style-\(name)").map({ String(decoding: $0, as: UTF8.self) }),
              let overlays = asset("overlays").flatMap({ try? JSONDecoder().decode([String: [String: String]].self, from: $0) }),
              let colors = overlays[name.hasPrefix("dark") ? "dark" : "light"] else {
            tell { $0.unavailable() }
            return
        }
        self.colors = colors
        MLNNetworkConfiguration.sharedManager.sessionConfiguration = MapRequests.configuration
        MapRequests.access = MapRequests.Access(files: files) { [weak self] file, read in
            self?.tell { $0.read(file, read) }
        }
        tell { $0.started() }
        let map = MLNMapView(frame: .zero, styleJSON: style.replacingOccurrences(
            of: "pmtiles://ARCHIVE", with: "pmtiles://\(files.archive.absoluteString)"))
        map.delegate = self
        map.automaticallyAdjustsContentInset = false
        // The credit beside the map is always readable, and the SDK's is behind a button.
        map.attributionButton.isHidden = true
        map.logoView.isHidden = true
        map.compassView.compassVisibility = .hidden
        map.isRotateEnabled = false
        map.isPitchEnabled = false
        map.minimumZoomLevel = model.zooms.lowerBound
        map.maximumZoomLevel = model.zooms.upperBound
        map.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        let tap = UITapGestureRecognizer(target: self, action: #selector(tapped))
        // A double tap zooms.
        for other in map.gestureRecognizers ?? [] where other is UITapGestureRecognizer { tap.require(toFail: other) }
        map.addGestureRecognizer(tap)
        frame.addSubview(map)
        self.map = map
        frame.laidOut = { [weak self] in self?.laidOut() }
    }

    /// The SDK's threads report too, and SwiftUI allows no change while it draws. A map that has gone is not heard.
    nonisolated private func tell(_ what: @escaping @MainActor (MapModel) -> Void) {
        DispatchQueue.main.async { [weak self] in
            guard let self, !isClosed else { return }
            what(model)
        }
    }

    private func laidOut() {
        guard let map else { return }
        // The SDK takes its size from its own layout.
        map.layoutIfNeeded()
        if !isReady {
            isReady = true
            if let camera = model.camera {
                map.setCenter(CLLocationCoordinate2D(latitude: camera.latitude, longitude: camera.longitude),
                              zoomLevel: camera.zoom, animated: false)
            }
            move(nextMove)
        }
        report()
    }

    private func report() {
        guard isReady, let map else { return }
        let (center, box) = (map.centerCoordinate, map.visibleCoordinateBounds)
        let camera = MapCamera(latitude: center.latitude, longitude: center.longitude, zoom: map.zoomLevel)
        let view = MapBox(west: box.sw.longitude, south: box.sw.latitude, east: box.ne.longitude, north: box.ne.latitude)
        tell { $0.moved(camera, view) }
    }

    func move(_ move: MapMove?) {
        nextMove = move
        guard isReady, let map, let move else { return }
        nextMove = nil
        var (center, zoom) = (map.centerCoordinate, move.zoom)
        if let box = move.box {
            let camera = map.cameraThatFitsCoordinateBounds(MLNCoordinateBoundsMake(
                CLLocationCoordinate2D(latitude: box.south, longitude: box.west),
                CLLocationCoordinate2D(latitude: box.north, longitude: box.east)))
            center = camera.centerCoordinate
            zoom = max(zoom, MLNZoomLevelForAltitude(camera.altitude, 0, center.latitude, map.bounds.size))
        }
        // No animation: nothing on the page moves by itself.
        map.setCenter(center, zoomLevel: zoom, animated: false)
        // The new view first: once the move is over, the files of what is in view are read.
        report()
        tell { $0.arrived(move) }
    }

    @objc private func tapped(_ tap: UITapGestureRecognizer) {
        guard let map else { return }
        if case .pins? = shown {
            if let id = pin(at: tap.location(in: map), on: map) { choose(.pin(id)) }
            return
        }
        // The number first, then the smallest area under the finger.
        let layers = ["counts"] + ["-zip", "-county", "states"].flatMap { end in added.filter { $0.hasSuffix(end) } }.map { "\($0)-fill" }
        for layer in layers {
            guard let feature = map.visibleFeatures(at: tap.location(in: map), styleLayerIdentifiers: [layer]).first,
                  let id = feature.attribute(forKey: "id") as? String else { continue }
            let counted = (feature.attribute(forKey: "level") as? String).flatMap(MapLevel.init)
            return choose(.area(counted ?? Self.level(layer), id))
        }
    }

    /// The nearest pin within a finger's width: a circle is smaller than a button should be.
    private func pin(at point: CGPoint, on map: MLNMapView) -> String? {
        let near = CGRect(origin: point, size: .zero).insetBy(dx: -22, dy: -22)
        func distance(_ feature: MLNFeature) -> CGFloat {
            let center = map.convert(feature.coordinate, toPointTo: map)
            return hypot(center.x - point.x, center.y - point.y)
        }
        return map.visibleFeatures(in: near, styleLayerIdentifiers: ["pins"]).min { distance($0) < distance($1) }?
            .attribute(forKey: "id") as? String
    }

    private static func level(_ file: String) -> MapLevel {
        file.contains("-zip") ? .zips : file.contains("-county") ? .counties : .states
    }

    func draw(_ overlay: MapOverlay?) {
        next = overlay
        guard let style, let overlay, overlay != shown, !isClosed else { return }
        shown = overlay
        switch overlay {
        case .areas(let drawing): draw(drawing, on: style)
        case .pins(let pins): draw(pins, on: style)
        }
    }

    private func draw(_ drawing: MapDrawing, on style: MLNStyle) {
        let wanted = Set(["states"] + drawing.counties.map { "\($0)-county" } + drawing.zips.map { "\($0)-zip" })
        // A state's files leave the memory with the state.
        for file in added.subtracting(wanted) {
            for id in ["\(file)-fill", "\(file)-line"] { style.layer(withIdentifier: id).map(style.removeLayer) }
            style.source(withIdentifier: file).map(style.removeSource)
            added.remove(file)
        }
        for file in wanted {
            if added.insert(file).inserted { addBoundary(style, file) }
            let level = Self.level(file)
            func selected(_ yes: Double, _ no: Double) -> NSExpression {
                NSExpression(forMLNConditional: NSPredicate(format: "id == %@", drawing.selected),
                             trueExpression: NSExpression(forConstantValue: yes), falseExpression: NSExpression(forConstantValue: no))
            }
            let counted = level == .zips ? NSPredicate(format: "%K IN %@", "id", drawing.zipIds) : nil
            if let fill = style.layer(withIdentifier: "\(file)-fill") as? MLNFillStyleLayer {
                fill.predicate = counted
                fill.fillOpacity = selected(level == .zips ? 0.3 : 0.15, level == .counties ? 0.025 : 0.09)
            }
            if let line = style.layer(withIdentifier: "\(file)-line") as? MLNLineStyleLayer {
                line.predicate = counted
                line.lineWidth = selected(2.5, 1)
            }
        }
        let counts = MLNShapeCollectionFeature(shapes: drawing.areas.map { area in
            let feature = MLNPointFeature()
            feature.coordinate = CLLocationCoordinate2D(latitude: area.latitude, longitude: area.longitude)
            feature.attributes = ["id": area.id, "level": area.level.rawValue, "number": String(area.count), "order": -area.count]
            return feature
        })
        if let source = style.source(withIdentifier: "counts") as? MLNShapeSource {
            source.shape = counts
        } else {
            let source = MLNShapeSource(identifier: "counts", shape: counts, options: nil)
            style.addSource(source)
            let layer = numbers("counts", source, size: 17)
            // Where two numbers would overlap, the larger one stays.
            layer.symbolSortKey = NSExpression(forKeyPath: "order")
            layer.textPadding = NSExpression(forConstantValue: 4)
            layer.textColor = color("text")
            layer.textHaloColor = color("halo")
            layer.textHaloWidth = NSExpression(forConstantValue: 2)
            style.addLayer(layer)
        }
    }

    private func numbers(_ id: String, _ source: MLNSource, size: Double) -> MLNSymbolStyleLayer {
        let layer = MLNSymbolStyleLayer(identifier: id, source: source)
        layer.text = NSExpression(forKeyPath: "number")
        layer.textFontNames = NSExpression(forConstantValue: [["Noto", "Sans", "Medium"].joined(separator: " ")])
        layer.textFontSize = NSExpression(forConstantValue: size)
        return layer
    }

    /// A small circle for a place, and a larger one with their number for several.
    private func draw(_ pins: [MapPin], on style: MLNStyle) {
        let shape = MLNShapeCollectionFeature(shapes: pins.map { pin in
            let feature = MLNPointFeature()
            feature.coordinate = CLLocationCoordinate2D(latitude: pin.latitude, longitude: pin.longitude)
            feature.attributes = ["id": pin.id, "number": String(pin.count), "places": pin.count]
            return feature
        })
        if let source = style.source(withIdentifier: "pins") as? MLNShapeSource {
            source.shape = shape
            return
        }
        let source = MLNShapeSource(identifier: "pins", shape: shape, options: nil)
        style.addSource(source)
        let several = NSPredicate(format: "%K > 1", "places")
        let circles = MLNCircleStyleLayer(identifier: "pins", source: source)
        circles.circleRadius = NSExpression(forMLNConditional: several, trueExpression: NSExpression(forConstantValue: 16),
                                            falseExpression: NSExpression(forConstantValue: 8))
        circles.circleColor = color("area")
        circles.circleStrokeColor = color("halo")
        circles.circleStrokeWidth = NSExpression(forConstantValue: 2)
        style.addLayer(circles)
        let counts = numbers("pin-counts", source, size: 14)
        counts.predicate = several
        counts.textColor = color("halo")
        // Every circle keeps its number, also where two of them overlap.
        counts.textAllowsOverlap = NSExpression(forConstantValue: true)
        counts.textIgnoresPlacement = NSExpression(forConstantValue: true)
        style.addLayer(counts)
    }

    private func addBoundary(_ style: MLNStyle, _ file: String) {
        let level = Self.level(file)
        let source = MLNShapeSource(identifier: file, url: files.boundary(file), options: nil)
        style.addSource(source)
        let fill = MLNFillStyleLayer(identifier: "\(file)-fill", source: source)
        fill.fillColor = color("area")
        let line = MLNLineStyleLayer(identifier: "\(file)-line", source: source)
        line.lineColor = color(level == .counties ? "county" : "area")
        for layer in [fill, line] {
            layer.minimumZoomLevel = Float(level.from)
            if level == .states { layer.maximumZoomLevel = Float(MapLevel.counties.from) }
            // Under the place names, which are the style's last layers.
            if let label = style.layer(withIdentifier: Self.firstLabel) {
                style.insertLayer(layer, below: label)
            } else {
                style.addLayer(layer)
            }
        }
    }

    /// The shared colors are written as `#12664f`.
    private func color(_ name: String) -> NSExpression {
        let value = colors[name].flatMap { Int($0.dropFirst(), radix: 16) } ?? 0
        func part(_ shift: Int) -> CGFloat { CGFloat(value >> shift & 255) / 255 }
        return NSExpression(forConstantValue: UIColor(red: part(16), green: part(8), blue: part(0), alpha: 1))
    }

    func close() {
        isClosed = true
        map?.delegate = nil
    }

    func mapView(_ mapView: MLNMapView, didFinishLoading style: MLNStyle) {
        self.style = style
        draw(next)
    }

    func mapView(_ mapView: MLNMapView, regionDidChangeAnimated animated: Bool) { report() }

    nonisolated func mapViewDidFailLoadingMap(_ mapView: MLNMapView, withError error: Error) { tell { $0.unavailable() } }

    // Called on the SDK's own threads.
    nonisolated func mapView(_ mapView: MLNMapView, tileDidTriggerAction operation: MLNTileOperation, x: Int, y: Int, z: Int,
                 wrap: Int, overscaledZ: Int, sourceID: String) {
        if operation == .endParse && sourceID == "protomaps" { tell { $0.drawn() } }
    }
}
