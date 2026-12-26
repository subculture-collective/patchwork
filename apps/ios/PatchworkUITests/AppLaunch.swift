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
        // What arrives late can push the element away while it settles.
        for _ in 0..<3 {
            // Text twice as long makes a page of many screens. What is not further down can be above.
            // Stop looking once it is there: every look takes a second on GitHub's Macs.
            for _ in 0..<24 {
                if element.waitForExistence(timeout: 1) && takesTaps(element) { break }
                swipeUp(velocity: .slow)
            }
            for _ in 0..<24 {
                if element.exists && takesTaps(element) { break }
                swipeDown(velocity: .slow)
            }
            guard element.exists && takesTaps(element) else { break }
            settle(element)
            if element.exists && takesTaps(element) { break }
        }
        XCTAssertTrue(element.exists && element.isHittable, "Cannot reach \(identifier): \(debugDescription)", file: file, line: line)
        return element
    }

    /// Waits until the element neither moves nor changes for a second, because an answer can still be on its way.
    private func settle(_ element: XCUIElement) {
        func look() -> String? {
            guard element.exists, let seen = try? element.snapshot() else { return nil }
            return "\(seen.frame) \(seen.label) \(seen.value ?? "") \(seen.isEnabled)"
        }
        var before = look()
        for _ in 0..<10 {
            Thread.sleep(forTimeInterval: 1)
            let now = look()
            if now == before { return }
            before = now
        }
    }

    /// Where a finger can reach the element. A row that is just leaving can still exist without a place on screen,
    /// and asking whether that one can be hit fails the test.
    private func place(of element: XCUIElement) -> CGRect? {
        guard let row = try? element.snapshot().frame, !row.isEmpty, frame.intersects(row),
              element.isHittable else { return nil }
        return row
    }

    /// iOS keeps the strip along the bottom of the screen for itself, and a tap there is lost.
    private func takesTaps(_ element: XCUIElement) -> Bool {
        guard let row = place(of: element) else { return false }
        return row.minY + min(row.height / 2, 22) < frame.maxY - 34
    }

    /// Taps this row until the next screen shows. On a slow simulator a tap can be lost.
    func tap(_ identifier: String, toSee next: String, file: StaticString = #filePath, line: UInt = #line) {
        let screen = descendants(matching: .any)[next].firstMatch
        for _ in 0..<3 {
            reach(identifier, file: file, line: line).tap()
            if screen.waitForExistence(timeout: 10) { return }
            // What the button did can be said above what is on screen.
            for _ in 0..<6 where !screen.exists { swipeDown(velocity: .slow) }
            if screen.exists { return }
            pull(identifier)
        }
        XCTFail("Tapping \(identifier) does not open \(next)", file: file, line: line)
    }

    /// Like `reach`, but never drags a map on the page, which would move the map and not the page.
    func reachPastMap(_ identifier: String, below: Bool = true, file: StaticString = #filePath,
                      line: UInt = #line) -> XCUIElement {
        let element = descendants(matching: .any)[identifier].firstMatch
        let map = descendants(matching: .any)["map.view"].firstMatch
        for _ in 0..<12 {
            if element.waitForExistence(timeout: 1) && element.isHittable { break }
            let onMap = { (y: Double) in map.exists && (map.frame.minY...map.frame.maxY).contains(self.frame.height * y) }
            let starts = below ? [0.85, 0.6, 0.35] : [0.25, 0.5, 0.75]
            let start = starts.first { !onMap($0) } ?? starts[0]
            let end = below ? max(0.12, start - 0.4) : min(0.88, start + 0.4)
            coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: start))
                .press(forDuration: 0.05, thenDragTo: coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: end)))
        }
        XCTAssertTrue(element.exists && element.isHittable, "Cannot find \(identifier)", file: file, line: line)
        return element
    }

    /// Like `reach`, for a row that may be above what is on screen.
    func reachAbove(_ identifier: String, file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        let element = descendants(matching: .any)[identifier].firstMatch
        for _ in 0..<12 {
            if element.exists && place(of: element) != nil { break }
            swipeDown(velocity: .slow)
        }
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
