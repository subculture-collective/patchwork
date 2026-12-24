import XCTest

extension XCUIApplication {
    /// Starts the app as on a phone set to `language` and `region`, on the Browse tab, where most
    /// journeys begin. Pass `tab: nil` for the first screen that a person sees.
    static func launched(language: String = "en", region: String = "en_US", options: [String] = [],
                         tab: String? = "browse") -> XCUIApplication {
        let app = XCUIApplication()
        let start = tab.map { ["-PatchworkStartTab", $0] } ?? []
        app.launchArguments = ["-AppleLanguages", "(\(language))", "-AppleLocale", region] + start + options
        app.launch()
        return app
    }

    /// The element with this accessibility identifier, scrolled to where it can be tapped.
    func reach(_ identifier: String, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let element = descendants(matching: .any)[identifier].firstMatch
        for _ in 0..<12 where !(element.waitForExistence(timeout: 1) && element.isHittable) { swipeUp(velocity: .slow) }
        XCTAssertTrue(element.exists && element.isHittable, "Cannot reach \(identifier): \(debugDescription)", file: file, line: line)
        return element
    }

    /// Taps this row until the next screen shows. On a slow simulator a tap can be lost.
    func tap(_ identifier: String, toSee next: String, file: StaticString = #filePath, line: UInt = #line) {
        let screen = descendants(matching: .any)[next].firstMatch
        for _ in 0..<3 {
            reach(identifier, file: file, line: line).tap()
            if screen.waitForExistence(timeout: 10) { return }
            pull(identifier)
        }
        XCTFail("Tapping \(identifier) does not open \(next)", file: file, line: line)
    }

    /// Like `reach`, for a row that may be above what is on screen.
    func reachAbove(_ identifier: String, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let element = descendants(matching: .any)[identifier].firstMatch
        for _ in 0..<6 where !(element.exists && element.isHittable) { swipeDown(velocity: .slow) }
        return reach(identifier, file: file, line: line)
    }

    /// Moves a row down when it is partly under the bar at the top. It then still counts as hittable, but the bar
    /// takes the tap.
    func pull(_ identifier: String) {
        let bar = navigationBars.firstMatch, row = descendants(matching: .any)[identifier].firstMatch
        guard bar.exists, row.exists, row.frame.midY < bar.frame.maxY,
              !bar.descendants(matching: .any)[identifier].exists else { return }
        swipeDown(velocity: .slow)
    }
}
