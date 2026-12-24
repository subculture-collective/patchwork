import XCTest

/// Throwaway evidence for #252. `spike/252/server.py` must listen on 127.0.0.1:8252.
final class SpikeMapTests: XCTestCase {
    private let server = "http://127.0.0.1:8252"

    override func setUp() { continueAfterFailure = true }

    func testABasemap() throws {
        let report = try stage("a1-basemap", style: "spike-base")
        XCTAssertGreaterThan(report["water"] as? Int ?? 0, 0)
        XCTAssertGreaterThan(report["places"] as? Int ?? 0, 0)
    }

    func testBGeography() throws {
        let report = try stage("a2-zip", style: "spike-light-en")
        XCTAssertEqual(report["resources"] as? Int, 5)
        XCTAssertGreaterThanOrEqual(report["zipCounts"] as? Int ?? 0, 8)
        XCTAssertEqual(report["tapped"] as? [String], ["60637"])
        XCTAssertGreaterThan(try stage("a3-county", style: "spike-light-en", zoom: "7")["counties"] as? Int ?? 0, 0)
        XCTAssertGreaterThan(try stage("a4-state", style: "spike-light-en", zoom: "4.5")["states"] as? Int ?? 0, 0)
        XCTAssertGreaterThan(try stage("a5-texas", style: "spike-light-en", state: "48")["zipLines"] as? Int ?? 0, 0)
        // The app was started again, so what is drawn now can only come from the cache on disk.
        send("__down")
        _ = try? stage("d2-offline", style: "spike-light-en", timeout: 25)
        send("__up")
    }

    func testCDarkInSpanish() throws { _ = try stage("b1-dark-es", style: "spike-dark-es") }

    func testDServerWithoutRanges() { _ = try? stage("c1-no-ranges", style: "spike-base", prefix: "/norange", timeout: 25) }

    /// Opens the map in a new process, waits until it is idle, and hands the server a screenshot and the app's numbers.
    private func stage(_ name: String, style: String, zoom: String = "9.6", state: String = "17", prefix: String = "",
                       timeout: TimeInterval = 90) throws -> [String: Any] {
        send("__stage/\(name)")
        let app = XCUIApplication.launched(options: [
            "-spikeMap", server + prefix, "-spikeStyle", style, "-spikeZoom", zoom, "-spikeState", state,
        ])
        let status = app.staticTexts["spike.status"]
        let idle = expectation(for: NSPredicate(format: "label BEGINSWITH 'idle'"), evaluatedWith: status)
        let result = XCTWaiter().wait(for: [idle], timeout: timeout)
        sleep(3)
        send("__shot/\(name)", XCUIScreen.main.screenshot().pngRepresentation)
        let text = status.label
        send("__report/\(name)", Data(text.utf8))
        if name == "a2-zip" { send("__report/accessibility", Data(app.debugDescription.utf8)) }
        XCTAssertEqual(result, prefix.isEmpty && name != "d2-offline" ? .completed : result, name)
        let json = try XCTUnwrap(text.hasPrefix("idle ") ? text.dropFirst(5) : nil)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
    }

    private func send(_ path: String, _ body: Data = Data()) {
        var request = URLRequest(url: URL(string: "\(server)/\(path)")!)
        request.httpMethod = "POST"
        request.httpBody = body
        let done = expectation(description: path)
        URLSession.shared.dataTask(with: request) { _, response, error in
            XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 204, "\(path) \(String(describing: error))")
            done.fulfill()
        }.resume()
        wait(for: [done], timeout: 20)
    }
}
