import Foundation

/// The interface language chosen in Settings. It is stored on this phone only.
enum AppLanguage {
    static let storageKey = "appLanguage"
    /// Follow the phone. The system falls back to English when no phone language is bundled.
    static let system = "system"

    /// The languages in `localizations`, which is `Bundle.main.localizations` in the app.
    static func available(in localizations: [String]) -> [String] {
        localizations.filter { $0 != "Base" }.sorted()
    }

    /// `device` in the chosen language. The region, calendar, clock and units stay the person's own.
    static func locale(for choice: String, available: [String], device: Locale) -> Locale {
        guard available.contains(choice) else { return device }
        var components = Locale.Components(locale: device)
        components.languageComponents = Locale.Language.Components(identifier: choice)
        components.languageComponents.region = device.region
        // Otherwise the new language can bring its own digits and clock.
        components.numberingSystem = device.numberingSystem
        components.hourCycle = device.hourCycle
        return Locale(components: components)
    }

    /// The language's name in that language, for example "Español".
    static func name(of language: String) -> String {
        let locale = Locale(identifier: language)
        return (locale.localizedString(forIdentifier: language) ?? language).capitalized(with: locale)
    }
}
