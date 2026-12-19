import SwiftUI
import MapKit

// A wind and rain map, opened from the weather tile. Like the rest of the weather it is opt-in:
// nothing is fetched unless the weather is on and this window is open, and only the map area is sent.
// Wind: Open-Meteo, one request for a coarse grid over the visible area. Rain: RainViewer radar tiles
// (free for personal use, no key; past 2 hours, zoom 7 at most since 2026, so closer tiles are cut from zoom 7).

// MARK: - Pure parts (tested)

/// A coarse grid of points over a map area, evenly spaced on screen, north row first.
struct WindGrid {
    let rect: MKMapRect
    let cols: Int
    let rows: Int

    /// About `target` points, shaped like the area. Open-Meteo counts each point as a call, so keep it small.
    static func layout(for rect: MKMapRect, target: Int = 48) -> WindGrid {
        let aspect = min(4, max(0.25, rect.width / max(rect.height, 1)))
        let rows = min(10, max(3, Int((Double(target) / aspect).squareRoot().rounded())))
        let cols = min(12, max(3, Int((Double(target) / Double(rows)).rounded())))
        return WindGrid(rect: rect, cols: cols, rows: rows)
    }

    /// Row-major coordinates, rounded to two decimals (about 1 km).
    var points: [CLLocationCoordinate2D] {
        (0..<rows).flatMap { r in
            (0..<cols).map { c in
                let p = MKMapPoint(x: rect.minX + rect.width * Double(c) / Double(cols - 1),
                                   y: rect.minY + rect.height * Double(r) / Double(rows - 1)).coordinate
                return CLLocationCoordinate2D(latitude: (p.latitude * 100).rounded() / 100,
                                              longitude: (p.longitude * 100).rounded() / 100)
            }
        }
    }

    /// The area to fetch for what's on screen: a little wider, so small moves need no new request.
    static func fetchRect(for visible: MKMapRect) -> MKMapRect {
        visible.insetBy(dx: -visible.width * 0.15, dy: -visible.height * 0.15).intersection(.world)
    }

    /// A new request is needed when the view leaves the fetched area or zooms in a lot.
    static func needsRefetch(visible: MKMapRect, fetched: MKMapRect?) -> Bool {
        guard let fetched else { return true }
        return !fetched.contains(visible.intersection(.world)) || visible.width < fetched.width / 4
    }
}

/// Wind on a grid: east (u) and north (v) parts in m/s.
struct WindField {
    let grid: WindGrid
    let u: [Float]
    let v: [Float]

    /// Bilinear blend of the four grid points around `p`; nil outside the grid.
    func sample(_ p: MKMapPoint) -> SIMD2<Float>? {
        let cols = grid.cols, rows = grid.rows, r = grid.rect
        guard r.width > 0, r.height > 0 else { return nil }
        let fx = (p.x - r.minX) / r.width * Double(cols - 1)
        let fy = (p.y - r.minY) / r.height * Double(rows - 1)
        guard fx >= 0, fy >= 0, fx <= Double(cols - 1), fy <= Double(rows - 1) else { return nil }
        let c0 = min(Int(fx), cols - 2), r0 = min(Int(fy), rows - 2)
        let tx = Float(fx - Double(c0)), ty = Float(fy - Double(r0))
        func blend(_ a: [Float]) -> Float {
            let top = a[r0 * cols + c0] * (1 - tx) + a[r0 * cols + c0 + 1] * tx
            let bottom = a[(r0 + 1) * cols + c0] * (1 - tx) + a[(r0 + 1) * cols + c0 + 1] * tx
            return top * (1 - ty) + bottom * ty
        }
        return SIMD2(blend(u), blend(v))
    }

    /// Speed + "from" direction (degrees, clockwise from north) to east/north parts.
    static func components(speed: Double, from degrees: Double) -> SIMD2<Float> {
        let a = degrees * .pi / 180
        return SIMD2(Float(-speed * sin(a)), Float(-speed * cos(a)))
    }

    /// Open-Meteo answers one object for one point and a list for several; both work.
    static func parse(_ data: Data, grid: WindGrid) throws -> WindField {
        struct Point: Decodable {
            struct Current: Decodable { let wind_speed_10m: Double?; let wind_direction_10m: Double? }
            let location_id: Int?
            let current: Current
        }
        let list = try (try? JSONDecoder().decode([Point].self, from: data)) ?? [JSONDecoder().decode(Point.self, from: data)]
        let sorted = list.enumerated().sorted { ($0.element.location_id ?? $0.offset) < ($1.element.location_id ?? $1.offset) }.map(\.element)
        guard sorted.count == grid.cols * grid.rows else { throw URLError(.cannotParseResponse) }
        let parts = sorted.map { components(speed: $0.current.wind_speed_10m ?? 0, from: $0.current.wind_direction_10m ?? 0) }
        return WindField(grid: grid, u: parts.map(\.x), v: parts.map(\.y))
    }

    static func url(for grid: WindGrid) -> URL {
        let pts = grid.points
        var c = URLComponents(string: "https://api.open-meteo.com/v1/forecast")!
        c.queryItems = [
            .init(name: "latitude", value: pts.map { String($0.latitude) }.joined(separator: ",")),
            .init(name: "longitude", value: pts.map { String($0.longitude) }.joined(separator: ",")),
            .init(name: "current", value: "wind_speed_10m,wind_direction_10m"),
            .init(name: "wind_speed_unit", value: "ms"),
        ]
        return c.url!
    }
}

/// RainViewer's list of radar frames.
struct RadarFrames: Decodable {
    struct Frame: Decodable, Equatable { let time: Int; let path: String }
    struct Radar: Decodable { let past: [Frame] }
    let host: String
    let radar: Radar

    static let url = URL(string: "https://api.rainviewer.com/public/weather-maps.json")!
    /// RainViewer serves zoom 7 at most (since January 2026).
    static let maxZoom = 7

    /// Which RainViewer tile to load for a map tile, and which part of it to cut out (unit square, top-left origin).
    static func source(z: Int, x: Int, y: Int) -> (z: Int, x: Int, y: Int, crop: CGRect) {
        guard z > maxZoom else { return (z, x, y, CGRect(x: 0, y: 0, width: 1, height: 1)) }
        let d = z - maxZoom, n = 1 << d
        let px = x >> d, py = y >> d
        let size = 1 / Double(n)
        return (maxZoom, px, py, CGRect(x: Double(x - px * n) * size, y: Double(y - py * n) * size, width: size, height: size))
    }

    /// 256 px tiles, colour scheme 2 (Universal Blue, the only one left), smoothed, snow shown.
    func tileURL(_ frame: Frame, z: Int, x: Int, y: Int) -> URL? {
        URL(string: "\(host)\(frame.path)/256/\(z)/\(x)/\(y)/2/1_1.png")
    }
}

// MARK: - Model

@MainActor final class WeatherMapModel: ObservableObject {
    enum Mode: Hashable { case wind, rain }

    @Published var mode: Mode = .wind { didSet { if mode == .rain { Task { await loadFrames() } } else { settled(lastRect) } } }
    @Published private(set) var field: WindField?
    @Published private(set) var status = ""
    @Published private(set) var frames: [RadarFrames.Frame] = []
    @Published var frame = 0 { didSet { scheduleOverlay() } }
    @Published private(set) var overlay: RadarOverlay?

    private var radar: RadarFrames?
    private var framesAt: Date?
    private var fetched: MKMapRect?
    private var fetchedAt: Date?
    private var lastRect = MKMapRect.null
    private var pending: Task<Void, Never>?
    private var overlayTask: Task<Void, Never>?
    private static let session = URLSession(configuration: .ephemeral)

    /// The map stopped moving. Waits a moment, then fetches wind for the new area only if needed.
    func settled(_ rect: MKMapRect) {
        lastRect = rect
        guard mode == .wind, Weather.shared.enabled, !rect.isNull else { return }
        let stale = fetchedAt.map { Date().timeIntervalSince($0) > 1800 } ?? true
        guard stale || WindGrid.needsRefetch(visible: rect, fetched: fetched) else { return }
        pending?.cancel()
        pending = Task {
            try? await Task.sleep(for: .milliseconds(600))
            guard !Task.isCancelled else { return }
            await fetchWind(WindGrid.layout(for: WindGrid.fetchRect(for: rect)))
        }
    }

    private func fetchWind(_ grid: WindGrid) async {
        if field == nil { status = "Loading…" }
        do {
            let (data, _) = try await Self.session.data(from: WindField.url(for: grid))
            guard !Task.isCancelled else { return }
            field = try WindField.parse(data, grid: grid)
            fetched = grid.rect
            fetchedAt = Date()
            status = ""
        } catch {
            if !Task.isCancelled { status = "Couldn't get the wind." }
        }
    }

    private func loadFrames() async {
        guard Weather.shared.enabled else { return }
        if let framesAt, Date().timeIntervalSince(framesAt) < 600, !frames.isEmpty { return }
        status = "Loading…"
        do {
            let (data, _) = try await Self.session.data(from: RadarFrames.url)
            let r = try JSONDecoder().decode(RadarFrames.self, from: data)
            radar = r
            framesAt = Date()
            frames = r.radar.past
            status = frames.isEmpty ? "No radar right now." : ""
            frame = max(0, frames.count - 1)
        } catch {
            status = "Couldn't get the radar."
        }
    }

    /// Waits until the slider rests, so dragging across frames doesn't download every one.
    private func scheduleOverlay() {
        overlayTask?.cancel()
        overlayTask = Task {
            try? await Task.sleep(for: .milliseconds(250))
            guard !Task.isCancelled, let radar, frames.indices.contains(frame) else { return }
            overlay = RadarOverlay(radar: radar, frame: frames[frame])
        }
    }

    func stop() {
        pending?.cancel()
        overlayTask?.cancel()
        RadarTiles.shared.clear()
    }
}

// MARK: - Radar tiles

/// Fetches each RainViewer tile once while the map is open (RainViewer allows 100 requests a minute).
@MainActor final class RadarTiles {
    static let shared = RadarTiles()
    private var cache: [URL: Data] = [:]
    private var inFlight: [URL: Task<Data?, Never>] = [:]
    private static let session = URLSession(configuration: .ephemeral)

    func data(_ url: URL) async -> Data? {
        if let d = cache[url] { return d }
        if let t = inFlight[url] { return await t.value }
        let t = Task { () -> Data? in
            guard let (d, r) = try? await Self.session.data(from: url), (r as? HTTPURLResponse)?.statusCode == 200 else { return nil }
            return d
        }
        inFlight[url] = t
        let d = await t.value
        inFlight[url] = nil
        if let d {
            if cache.count > 400 { cache.removeAll() }
            cache[url] = d
        }
        return d
    }

    func clear() { cache.removeAll(); inFlight.removeAll() }
}

final class RadarOverlay: MKTileOverlay {
    let radar: RadarFrames
    let frame: RadarFrames.Frame

    init(radar: RadarFrames, frame: RadarFrames.Frame) {
        self.radar = radar
        self.frame = frame
        super.init(urlTemplate: nil)
        tileSize = CGSize(width: 256, height: 256)
        canReplaceMapContent = false
    }

    override func loadTile(at path: MKTileOverlayPath, result: @escaping (Data?, Error?) -> Void) {
        let s = RadarFrames.source(z: path.z, x: path.x, y: path.y)
        guard let url = radar.tileURL(frame, z: s.z, x: s.x, y: s.y) else { return result(nil, nil) }
        Task { @MainActor in
            guard let data = await RadarTiles.shared.data(url) else { return result(nil, nil) }
            result(s.crop.width < 1 ? Self.cut(data, s.crop) : data, nil)
        }
    }

    /// Cuts a part of a zoom-7 tile and scales it up to a full tile.
    private static func cut(_ data: Data, _ crop: CGRect) -> Data? {
        guard let src = NSBitmapImageRep(data: data)?.cgImage else { return nil }
        let w = Double(src.width), h = Double(src.height)
        guard let part = src.cropping(to: CGRect(x: crop.minX * w, y: crop.minY * h, width: crop.width * w, height: crop.height * h)),
              let ctx = CGContext(data: nil, width: 256, height: 256, bitsPerComponent: 8, bytesPerRow: 0,
                                  space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return nil }
        ctx.interpolationQuality = .medium
        ctx.draw(part, in: CGRect(x: 0, y: 0, width: 256, height: 256))
        return ctx.makeImage().flatMap { NSBitmapImageRep(cgImage: $0).representation(using: .png, properties: [:]) }
    }
}

// MARK: - Wind streaks

/// Particles that drift with the wind. A plain class: the canvas steps it each frame without redrawing SwiftUI.
final class WindParticles {
    private struct P { var x, y: Double; var age, life: Float }
    private var ps: [P] = []
    private var last: Date?
    /// What the map shows right now, set by the map as it moves.
    var rect = MKMapRect.null

    /// Screen pixels per second for each m/s of wind.
    private let pxPerMS: Float = 5

    func draw(_ ctx: inout GraphicsContext, size: CGSize, now: Date, field: WindField?, color: Color) {
        guard let field, !rect.isNull, size.width > 0, rect.width > 0 else { last = nil; return }
        let dt = Float(min(0.1, last.map { now.timeIntervalSince($0) } ?? 0))
        last = now
        let scale = rect.width / size.width   // map points per pixel
        let target = min(900, Int(size.width * size.height / 1100))
        if ps.count > target { ps.removeLast(ps.count - target) }
        while ps.count < target { ps.append(spawn(randomAge: true)) }

        var paths = [Path](repeating: Path(), count: 4)
        for i in ps.indices {
            var p = ps[i]
            p.age += dt
            guard p.age < p.life, rect.contains(MKMapPoint(x: p.x, y: p.y)),
                  let w = field.sample(MKMapPoint(x: p.x, y: p.y)) else { ps[i] = spawn(randomAge: false); continue }
            let vx = w.x * pxPerMS, vy = -w.y * pxPerMS            // screen px/s; north is up
            p.x += Double(vx * dt) * scale
            p.y += Double(vy * dt) * scale
            ps[i] = p
            let sx = (p.x - rect.minX) / scale, sy = (p.y - rect.minY) / scale
            let speed = min(1, (w.x * w.x + w.y * w.y).squareRoot() / 15)
            let fade = sin(Float.pi * p.age / p.life)
            let bucket = min(3, Int(fade * (0.3 + 0.7 * speed) * 4))
            var path = paths[bucket]
            path.move(to: CGPoint(x: sx, y: sy))
            path.addLine(to: CGPoint(x: sx - Double(vx) * 0.35, y: sy - Double(vy) * 0.35))   // tail: where it was 0.35 s ago
            paths[bucket] = path
        }
        for (i, path) in paths.enumerated() {
            ctx.stroke(path, with: .color(color.opacity(0.12 + Double(i) * 0.22)), style: StrokeStyle(lineWidth: 1.3, lineCap: .round))
        }
    }

    private func spawn(randomAge: Bool) -> P {
        let life = Float.random(in: 1.5...3.5)
        return P(x: rect.minX + Double.random(in: 0...1) * rect.width, y: rect.minY + Double.random(in: 0...1) * rect.height,
                 age: randomAge ? Float.random(in: 0..<life) : 0, life: life)
    }
}

// MARK: - Views

struct WeatherMapView: View {
    @ObservedObject private var weather = Weather.shared
    @StateObject private var model = WeatherMapModel()
    @State private var particles = WindParticles()
    @State private var visible = true
    @Environment(\.accent) private var accent

    var body: some View {
        ZStack(alignment: .top) {
            if weather.enabled, let (lat, lon) = weather.coords {
                WeatherMKMap(center: CLLocationCoordinate2D(latitude: lat, longitude: lon),
                             overlay: model.mode == .rain ? model.overlay : nil,
                             particles: particles, visible: $visible) { model.settled($0) }
                    .overlay {
                        if model.mode == .wind {
                            TimelineView(.animation(minimumInterval: 1.0 / 30, paused: !visible || model.field == nil)) { t in
                                Canvas { ctx, size in
                                    particles.draw(&ctx, size: size, now: t.date, field: model.field, color: C.text)
                                }
                            }
                            .allowsHitTesting(false)
                        }
                    }
                controls
            } else {
                Text(weather.enabled ? "Finding your area…" : "Weather is off.")
                    .font(F.body).foregroundStyle(C.text2)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .frame(minWidth: 520, minHeight: 420)
        .background(C.bg)
        .foregroundStyle(C.text)
        .onDisappear { model.stop() }
    }

    private var controls: some View {
        HStack(alignment: .center, spacing: 10) {
            PillPicker(selection: $model.mode, options: [("Wind", .wind), ("Rain", .rain)])
            if model.mode == .rain, model.frames.count > 1 {
                FrameSlider(count: model.frames.count, index: $model.frame)
                Text(clock(Date(timeIntervalSince1970: TimeInterval(model.frames[min(model.frame, model.frames.count - 1)].time))))
                    .font(F.mono(11)).foregroundStyle(C.text2)
            }
            if !model.status.isEmpty { Text(model.status).font(F.label).foregroundStyle(C.text2) }
            Spacer(minLength: 0)
            credit
        }
        .padding(10)
        .background(RoundedRectangle(cornerRadius: 12).fill(C.tile))
        .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(C.border, lineWidth: 1))
        .padding(12)
    }

    @ViewBuilder private var credit: some View {
        if model.mode == .rain {
            SwiftUI.Link("RainViewer", destination: URL(string: "https://www.rainviewer.com/")!).font(F.label).foregroundStyle(C.muted)
        } else {
            SwiftUI.Link("Open-Meteo", destination: URL(string: "https://open-meteo.com/")!).font(F.label).foregroundStyle(C.muted)
        }
    }
}

/// A row of small ticks, one per radar frame; click or drag to pick one.
private struct FrameSlider: View {
    let count: Int
    @Binding var index: Int
    @Environment(\.accent) private var accent

    var body: some View {
        GeometryReader { geo in
            HStack(spacing: 3) {
                ForEach(0..<count, id: \.self) { i in
                    Capsule().fill(i == index ? accent.accent : (i < index ? accent.border : C.border))
                        .frame(height: i == index ? 12 : 6)
                }
            }
            .frame(maxHeight: .infinity)
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0).onChanged { g in
                let i = Int(g.location.x / max(geo.size.width, 1) * Double(count))
                index = min(count - 1, max(0, i))
            })
        }
        .frame(width: CGFloat(count) * 12, height: 20)
        .accessibilityElement()
        .accessibilityLabel("Radar time")
        .accessibilityAdjustableAction { d in index = min(count - 1, max(0, index + (d == .increment ? 1 : -1))) }
    }
}

/// MKMapView, because SwiftUI's Map can't show tile overlays.
private struct WeatherMKMap: NSViewRepresentable {
    let center: CLLocationCoordinate2D
    let overlay: RadarOverlay?
    let particles: WindParticles
    @Binding var visible: Bool
    let settled: (MKMapRect) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeNSView(context: Context) -> MKMapView {
        let m = MKMapView()
        m.appearance = NSAppearance(named: .darkAqua)
        let config = MKStandardMapConfiguration(elevationStyle: .flat, emphasisStyle: .muted)
        config.pointOfInterestFilter = .excludingAll
        m.preferredConfiguration = config
        m.showsCompass = false
        m.isPitchEnabled = false
        m.isRotateEnabled = false
        m.showsZoomControls = true
        m.cameraZoomRange = MKMapView.CameraZoomRange(minCenterCoordinateDistance: 30_000, maxCenterCoordinateDistance: 8_000_000)
        m.delegate = context.coordinator
        m.setRegion(MKCoordinateRegion(center: center, latitudinalMeters: 700_000, longitudinalMeters: 700_000), animated: false)
        context.coordinator.watch(m)
        return m
    }

    func updateNSView(_ m: MKMapView, context: Context) {
        context.coordinator.parent = self
        context.coordinator.show(overlay, on: m)
    }

    static func dismantleNSView(_ m: MKMapView, coordinator: Coordinator) {
        NotificationCenter.default.removeObserver(coordinator)
    }

    final class Coordinator: NSObject, MKMapViewDelegate {
        var parent: WeatherMKMap
        private weak var map: MKMapView?
        private var shown: RadarOverlay?

        init(_ parent: WeatherMKMap) { self.parent = parent }

        func watch(_ m: MKMapView) {
            map = m
            NotificationCenter.default.addObserver(self, selector: #selector(occlusion(_:)),
                                                   name: NSWindow.didChangeOcclusionStateNotification, object: nil)
        }

        /// Pauses the streaks while the window is hidden, minimised or covered.
        @objc private func occlusion(_ note: Notification) {
            guard let w = note.object as? NSWindow, w === map?.window else { return }
            let on = w.occlusionState.contains(.visible)
            DispatchQueue.main.async { if self.parent.visible != on { self.parent.visible = on } }
        }

        func show(_ overlay: RadarOverlay?, on m: MKMapView) {
            guard overlay !== shown else { return }
            shown = overlay
            if let overlay { m.addOverlay(overlay, level: .aboveRoads) }
            // Drop older frames a moment later, so the new one is drawn before the old one goes.
            let keep = overlay
            DispatchQueue.main.asyncAfter(deadline: .now() + (keep == nil ? 0 : 0.8)) { [weak m] in
                guard let m else { return }
                m.removeOverlays(m.overlays.filter { $0 !== keep && $0 !== self.shown })
            }
        }

        func mapView(_ m: MKMapView, rendererFor overlay: MKOverlay) -> MKOverlayRenderer {
            guard let tiles = overlay as? MKTileOverlay else { return MKOverlayRenderer(overlay: overlay) }
            let r = MKTileOverlayRenderer(tileOverlay: tiles)
            r.alpha = 0.75
            return r
        }

        func mapViewDidChangeVisibleRegion(_ m: MKMapView) { parent.particles.rect = m.visibleMapRect }

        func mapView(_ m: MKMapView, regionDidChangeAnimated animated: Bool) {
            let rect = m.visibleMapRect
            parent.particles.rect = rect
            DispatchQueue.main.async { self.parent.settled(rect) }
        }
    }
}
