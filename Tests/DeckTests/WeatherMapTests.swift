import XCTest
import MapKit
@testable import Deck

final class WeatherMapTests: XCTestCase {
    private func rect(_ lat: Double, _ lon: Double, span: Double) -> MKMapRect {
        let a = MKMapPoint(CLLocationCoordinate2D(latitude: lat + span / 2, longitude: lon - span / 2))
        let b = MKMapPoint(CLLocationCoordinate2D(latitude: lat - span / 2, longitude: lon + span / 2))
        return MKMapRect(x: a.x, y: a.y, width: b.x - a.x, height: b.y - a.y)
    }

    func testGridLayoutFollowsShapeAndStaysSmall() {
        let wide = MKMapRect(x: 0, y: 0, width: 2000, height: 1000)
        let g = WindGrid.layout(for: wide)
        XCTAssertGreaterThan(g.cols, g.rows)
        XCTAssertLessThanOrEqual(g.cols * g.rows, 60)
        let tall = WindGrid.layout(for: MKMapRect(x: 0, y: 0, width: 500, height: 2000))
        XCTAssertLessThan(tall.cols, tall.rows)
        XCTAssertGreaterThanOrEqual(tall.cols, 3)
    }

    func testGridPointsCoverCornersNorthFirstAndRounded() {
        let g = WindGrid.layout(for: rect(52.5, 13.4, span: 4))
        let pts = g.points
        XCTAssertEqual(pts.count, g.cols * g.rows)
        XCTAssertEqual(pts.first!.latitude, 54.5, accuracy: 0.01)    // top-left: north-west
        XCTAssertEqual(pts.first!.longitude, 11.4, accuracy: 0.01)
        XCTAssertEqual(pts.last!.latitude, 50.5, accuracy: 0.01)     // bottom-right: south-east
        XCTAssertEqual(pts.last!.longitude, 15.4, accuracy: 0.01)
        XCTAssertGreaterThan(pts[0].latitude, pts[g.cols].latitude)
        for p in pts { XCTAssertEqual(p.latitude * 100, (p.latitude * 100).rounded(), accuracy: 1e-6) }
    }

    func testRequestURLListsEveryPoint() {
        let g = WindGrid.layout(for: rect(52.5, 13.4, span: 4))
        let q = URLComponents(url: WindField.url(for: g), resolvingAgainstBaseURL: false)!.queryItems!
        let lats = q.first { $0.name == "latitude" }!.value!.split(separator: ",")
        XCTAssertEqual(lats.count, g.cols * g.rows)
        XCTAssertEqual(q.first { $0.name == "wind_speed_unit" }?.value, "ms")
    }

    func testRefetchOnlyWhenLeavingOrZoomingIn() {
        let visible = rect(52.5, 13.4, span: 4)
        let fetched = WindGrid.fetchRect(for: visible)
        XCTAssertTrue(WindGrid.needsRefetch(visible: visible, fetched: nil))
        XCTAssertFalse(WindGrid.needsRefetch(visible: visible, fetched: fetched))
        XCTAssertFalse(WindGrid.needsRefetch(visible: visible.offsetBy(dx: visible.width * 0.1, dy: 0), fetched: fetched))
        XCTAssertTrue(WindGrid.needsRefetch(visible: visible.offsetBy(dx: visible.width, dy: 0), fetched: fetched))
        XCTAssertTrue(WindGrid.needsRefetch(visible: rect(52.5, 13.4, span: 0.5), fetched: fetched))
    }

    func testComponentsFromDirection() {
        let west = WindField.components(speed: 10, from: 270)    // from the west: blows east
        XCTAssertEqual(west.x, 10, accuracy: 1e-4)
        XCTAssertEqual(west.y, 0, accuracy: 1e-4)
        let north = WindField.components(speed: 5, from: 0)      // from the north: blows south
        XCTAssertEqual(north.x, 0, accuracy: 1e-4)
        XCTAssertEqual(north.y, -5, accuracy: 1e-4)
    }

    func testBilinearSample() {
        let g = WindGrid(rect: MKMapRect(x: 0, y: 0, width: 100, height: 100), cols: 2, rows: 2)
        let f = WindField(grid: g, u: [0, 10, 20, 30], v: [1, 1, 1, 1])
        XCTAssertEqual(f.sample(MKMapPoint(x: 0, y: 0))!.x, 0)
        XCTAssertEqual(f.sample(MKMapPoint(x: 100, y: 100))!.x, 30)
        XCTAssertEqual(f.sample(MKMapPoint(x: 50, y: 50))!.x, 15, accuracy: 1e-4)
        XCTAssertEqual(f.sample(MKMapPoint(x: 50, y: 0))!.x, 5, accuracy: 1e-4)
        XCTAssertEqual(f.sample(MKMapPoint(x: 25, y: 50))!.y, 1, accuracy: 1e-4)
        XCTAssertNil(f.sample(MKMapPoint(x: 101, y: 50)))
    }

    func testParseListInLocationOrder() throws {
        let g = WindGrid(rect: MKMapRect(x: 0, y: 0, width: 100, height: 100), cols: 2, rows: 2)
        let json = """
        [{"current":{"wind_speed_10m":10,"wind_direction_10m":270}},
         {"location_id":2,"current":{"wind_speed_10m":3,"wind_direction_10m":0}},
         {"location_id":1,"current":{"wind_speed_10m":4,"wind_direction_10m":90}},
         {"location_id":3,"current":{"wind_speed_10m":null,"wind_direction_10m":null}}]
        """
        let f = try WindField.parse(Data(json.utf8), grid: g)
        XCTAssertEqual(f.u[0], 10, accuracy: 1e-4)
        XCTAssertEqual(f.u[1], -4, accuracy: 1e-4)     // id 1: from the east
        XCTAssertEqual(f.v[2], -3, accuracy: 1e-4)     // id 2: from the north
        XCTAssertEqual(f.u[3], 0)
    }

    func testParseSinglePointAndWrongCount() throws {
        let one = WindGrid(rect: MKMapRect(x: 0, y: 0, width: 1, height: 1), cols: 1, rows: 1)
        let json = #"{"current":{"wind_speed_10m":2,"wind_direction_10m":180}}"#
        XCTAssertEqual(try WindField.parse(Data(json.utf8), grid: one).v[0], 2, accuracy: 1e-4)
        let four = WindGrid(rect: MKMapRect(x: 0, y: 0, width: 1, height: 1), cols: 2, rows: 2)
        XCTAssertThrowsError(try WindField.parse(Data(json.utf8), grid: four))
    }

    func testRadarFramesAndTiles() throws {
        let json = #"{"version":"2.0","host":"https://tilecache.rainviewer.com","radar":{"past":[{"time":1797660600,"path":"/v2/radar/abc"}],"nowcast":[]},"satellite":{"infrared":[]}}"#
        let r = try JSONDecoder().decode(RadarFrames.self, from: Data(json.utf8))
        XCTAssertEqual(r.radar.past.count, 1)
        XCTAssertEqual(r.tileURL(r.radar.past[0], z: 5, x: 16, y: 10)?.absoluteString,
                       "https://tilecache.rainviewer.com/v2/radar/abc/256/5/16/10/2/1_1.png")
    }

    func testRadarZoomAboveSevenCutsFromParent() {
        let same = RadarFrames.source(z: 6, x: 33, y: 21)
        XCTAssertEqual(same.z, 6)
        XCTAssertEqual(same.crop, CGRect(x: 0, y: 0, width: 1, height: 1))
        let s = RadarFrames.source(z: 9, x: 275, y: 170)        // 2 levels deeper: a quarter of a zoom-7 tile
        XCTAssertEqual(s.z, 7)
        XCTAssertEqual(s.x, 68)
        XCTAssertEqual(s.y, 42)
        XCTAssertEqual(s.crop, CGRect(x: 0.75, y: 0.5, width: 0.25, height: 0.25))
    }
}
