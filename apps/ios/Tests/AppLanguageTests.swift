import XCTest
@testable import PatchworkCore

final class AppLanguageTests: XCTestCase {
    private let languages = ["en", "es"]

    func testChoiceChangesOnlyTheLanguage() {
        for (region, choice) in [("en_US", "es"), ("en_GB", "es"), ("es_MX", "en"), ("de_DE", "en"), ("fr_CA", "es"), ("ar_EG", "es")] {
            let device = Locale(identifier: region)
            let chosen = AppLanguage.locale(for: choice, available: languages, device: device)
            XCTAssertEqual(chosen.language.languageCode?.identifier, choice, region)
            XCTAssertEqual(chosen.region, device.region, region)
            XCTAssertEqual(chosen.measurementSystem, device.measurementSystem, region)
            XCTAssertEqual(chosen.currency, device.currency, region)
            XCTAssertEqual(chosen.firstDayOfWeek, device.firstDayOfWeek, region)
            XCTAssertEqual(chosen.hourCycle, device.hourCycle, region)
            XCTAssertEqual(chosen.calendar.identifier, device.calendar.identifier, region)
            XCTAssertEqual(chosen.numberingSystem, device.numberingSystem, region)
            // Locale data has no Canadian Spanish, and separators cannot be carried over one by one.
            if region == "fr_CA" { continue }
            XCTAssertEqual(chosen.decimalSeparator, device.decimalSeparator, region)
            XCTAssertEqual(chosen.groupingSeparator, device.groupingSeparator, region)
        }
    }

    func testPersonalClockAndWeekSettingsStay() {
        let device = Locale(identifier: "en_US@hours=h23;fw=mon")
        XCTAssertEqual(device.hourCycle, .zeroToTwentyThree)
        let chosen = AppLanguage.locale(for: "es", available: languages, device: device)
        XCTAssertEqual(chosen.hourCycle, .zeroToTwentyThree)
        XCTAssertEqual(chosen.firstDayOfWeek, .monday)
    }

    func testSystemAndUnknownChoicesFollowTheDevice() {
        let device = Locale(identifier: "fr_CA")
        for choice in [AppLanguage.system, "", "fr", "en-XA"] {
            XCTAssertEqual(AppLanguage.locale(for: choice, available: languages, device: device), device, choice)
        }
    }

    func testLanguagesComeFromTheBundleAndNameThemselves() {
        XCTAssertEqual(AppLanguage.available(in: ["es", "Base", "en"]), languages)
        XCTAssertEqual(languages.map(AppLanguage.name), ["English", "Español"])
    }
}
