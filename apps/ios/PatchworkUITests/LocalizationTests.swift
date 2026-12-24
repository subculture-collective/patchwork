import XCTest

final class LocalizationTests: XCTestCase {
    private let followPhone = ["-appLanguage", "system"]
    private let largestText = ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"]

    override func setUp() { continueAfterFailure = false }

    func testLanguageChoiceAppliesAtOnceAndSurvivesARelaunch() {
        let app = XCUIApplication.launched()
        app.tabBars.buttons["Settings"].tap()
        app.reach("language.es").tap()
        assertTabs(["Inicio", "Explorar", "Cuenta", "Ajustes"], in: app)
        XCTAssertTrue(app.navigationBars["Ajustes"].exists)
        XCTAssertEqual(app.reach("language.system").label, "Predeterminado del sistema")

        app.terminate()
        app.launch()
        assertTabs(["Inicio", "Explorar", "Cuenta", "Ajustes"], in: app)
        XCTAssertTrue(app.navigationBars["Patchwork"].exists)
        XCTAssertTrue(app.staticTexts["Encuentra solicitudes, ofertas y recursos públicos."].exists)

        app.tabBars.buttons["Ajustes"].tap()
        app.reach("language.system").tap()
        assertTabs(["Home", "Browse", "Account", "Settings"], in: app)
    }

    func testPhoneLanguageIsUsedUntilOneIsChosen() {
        let app = XCUIApplication.launched(language: "es", region: "es_MX", options: followPhone)
        assertTabs(["Inicio", "Explorar", "Cuenta", "Ajustes"], in: app)
        XCTAssertTrue(app.navigationBars["Patchwork"].exists)
    }

    func testUnsupportedPhoneLanguageFallsBackToEnglish() {
        let app = XCUIApplication.launched(language: "fr", region: "fr_CA", options: followPhone)
        assertTabs(["Home", "Browse", "Account", "Settings"], in: app)
    }

    func testDoubleLengthPseudolanguageWithLargestText() {
        let app = XCUIApplication.launched(options: followPhone + largestText + ["-NSDoubleLocalizedStrings", "YES"])
        assertTabs(["Home Home", "Browse Browse", "Account Account", "Settings Settings"], in: app)
        assertEverythingIsReachable(in: app)
    }

    func testRightToLeftPseudolanguageWithLargestText() {
        let app = XCUIApplication.launched(options: followPhone + largestText
            + ["-AppleTextDirection", "YES", "-NSForceRightToLeftWritingDirection", "YES"])
        assertTabs(["Home", "Browse", "Account", "Settings"], in: app)
        XCTAssertGreaterThan(app.tabBars.buttons["Browse"].frame.midX, app.tabBars.buttons["Settings"].frame.midX)
        assertEverythingIsReachable(in: app)
    }

    /// The test bundle contains the app's catalog, so this reads the same compiled resources.
    func testPluralsInBothLanguages() {
        let cases = [
            ("en_US", ["0 results", "1 result", "2 results", "1,000,000 results"]),
            ("es_US", ["0 resultados", "1 resultado", "2 resultados", "1,000,000 resultados"])
        ]
        for (locale, expected) in cases {
            for (count, text) in zip([0, 1, 2, 1_000_000], expected) {
                let resource = LocalizedStringResource("discovery.resultCount \(count)",
                    locale: Locale(identifier: locale), bundle: .forClass(LocalizationTests.self))
                XCTAssertEqual(String(localized: resource), text)
            }
        }
    }

    private func assertTabs(_ labels: [String], in app: XCUIApplication, line: UInt = #line) {
        for label in labels {
            XCTAssertTrue(app.tabBars.buttons[label].waitForExistence(timeout: 10), "No tab \(label)", line: line)
        }
    }

    private func assertEverythingIsReachable(in app: XCUIApplication) {
        let tabs = app.tabBars.buttons
        app.tap("browse.about", toSee: "about.content")
        XCTAssertTrue(app.reach("about.content").exists)
        tabs.element(boundBy: 2).tap()
        _ = app.reach("auth.handle")
        _ = app.reach("auth.start")
        tabs.element(boundBy: 3).tap()
        // Pseudolanguages are for tests only, so the choice is the phone's language or a real one.
        // A row is a text or a button, depending on the iOS version, and only rows near the screen exist.
        let choices = ["language.system", "language.en", "language.es"]
        var found = Set<String>()
        for identifier in choices + ["settings.about"] {
            _ = app.reach(identifier)
            found.formUnion(app.descendants(matching: .any)
                .matching(NSPredicate(format: "identifier BEGINSWITH 'language.'"))
                .allElementsBoundByIndex.map(\.identifier))
        }
        XCTAssertEqual(found, Set(choices))
        app.tap("settings.about", toSee: "about.content")
        XCTAssertTrue(app.reach("about.content").exists)
        for index in 0..<4 { XCTAssertTrue(tabs.element(boundBy: index).isHittable) }
    }
}
