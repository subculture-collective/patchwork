# iOS localization

Implements [#255](https://github.com/subculture-collective/patchwork/issues/255).
All copy in the screens is in one catalog, `apps/ios/Patchwork/Localizable.xcstrings`.
It is compiled into the app, so both languages work offline.

## Language choice

Settings offers System default, English and Spanish. The choice is stored on the
phone and is not sent to the server, so the screen says that notifications and
emails follow the language saved in the account, under Preferences. It applies at
once and stays after a relaunch. With System default, iOS picks the language, and falls back to English
when none of the phone's languages is in the app.

`AppLanguage.locale` changes only the language of the phone's locale and keeps
its region, calendar, clock, first day of the week, units and digits. The app
sets it as the SwiftUI locale, so month and day names follow the chosen language
while their order follows the region. One limit remains: iOS has no locale data
for some pairs, such as Spanish in Canada, and then uses the language's general
decimal and grouping signs.

The list in Settings comes from the languages compiled into the app. To add one,
add it to `knownRegions` in the Xcode project and translate every key. No screen
changes. The server's own languages are separate and remain English and Spanish.

## Using copy in Swift

Keys follow [the shared conventions](README.md#ownership-and-key-conventions).

- Plain copy: `Text("settings.language")`.
- With arguments: `Text("discovery.resultCount \(count)")`. SwiftUI adds the
  argument types to the key, so the catalog key is `discovery.resultCount %lld`
  for an `Int`, and `%@` for a `String`. The part before the space is the shared
  semantic ID. Values use numbered arguments: `%1$lld results`.
- Plurals: vary the value by plural in the catalog. English needs `one` and
  `other`; Spanish also needs `many`. The count is the first argument.
- Where an API needs a `String`, pass the SwiftUI locale:
  `String(localized: LocalizedStringResource("chat.shareTitle", locale: locale))`
  with `@Environment(\.locale) private var locale`. Plain
  `String(localized: "…")` uses the phone's language instead of the chosen one,
  and the check refuses it.
- Copy that stays the same in every language, such as the product name, is in the
  catalog with "Don't translate" (`shouldTranslate: false`). Xcode still exports
  it, so the check refuses an import that changes it. Build values in About
  and text written by members or public sources are shown as they are.
- Permission reasons: put the `…UsageDescription` key in `Info.plist` and its
  text, in both languages, in `Patchwork/InfoPlist.xcstrings`, where iOS looks
  for it. That file also holds the app's name. The app asks for one permission,
  location while in use (#475). The text for the exact location (#286) is under
  `NSLocationTemporaryUsageDescriptionDictionary`, and its own key goes in the catalog.

## Checks

```sh
rtk proxy python3 -B scripts/check_ios_localization.py
rtk proxy python3 -B -m unittest discover -s scripts -p 'test_ios_localization.py'
```

The check fails on:

- a missing, unfinished or unregistered translation, or a missing comment;
- a key that no Swift file uses, or a key in Swift that the catalog lacks;
- format arguments that differ from the key, and missing plural cases;
- hard-coded visible or accessibility text in Swift;
- a permission reason without both languages;
- copy that differs from the review record, or an unsorted catalog.

It reads Swift as text, not as a compiler. It cannot see copy that arrives through
a variable, or a wrong argument type such as an `Int` for `%@`, so look at a new
screen in both languages.

`ios-review.json` holds hashes of the English and Spanish copy. After changing
copy, read both languages in context, then run the check with
`--record-reviewed`. Do not run it only to silence a failure. The record says that
the copy was read, not that a Spanish speaker approved it.

Text from the server is shown as it is only where the app has no words of its own:
the reason for a planned pause, an unknown reason for a suggestion, and the reason
codes in a moderator's queue. An unknown error code shows the screen's general
failure text. The pause message arrives in the language the operator wrote it in.

## Translator handoff

Export and import with Xcode, on a Mac:

```sh
xcodebuild -exportLocalizations -project apps/ios/Patchwork.xcodeproj \
  -localizationPath apps/ios/.build/translations -exportLanguage es
python3 -B apps/ios/scripts/import_translations.py apps/ios/.build/translations/es.xcloc
```

Import with this script, not with Xcode alone. English has no `many` plural, and
Xcode 16.4 and 26.3 drop the Spanish one on import. The script runs Xcode's import
and puts that case back from the package.

Send the `es.xcloc` package, which contains XLIFF, with the glossary in
[the handoff guide](README.md). After importing, read the diff, look at the
affected screens and run the check with `--record-reviewed`.

`apps/ios/scripts/round-trip-translations.py` does this in a temporary copy of the
app, and CI runs it for every branch that touches `apps/ios`. It checks that the
export holds every key in the catalogs, that an unchanged import matches the
review record and adds no files, and that changing one text and two plural cases
changes only those two keys. It does not show that a translator reviewed anything.

## Interface tests

`PatchworkUITests/LocalizationTests.swift` covers the language choice and relaunch,
the phone's language, the English fallback, and plurals in both languages. It also
opens the tabs, About and the language choices with Xcode's double-length and
right-to-left pseudolanguages at the largest accessibility text size.

`LongTextJourneyTests.swift` does the same with a fictional member's screens: the
crisis lines, consent, writing a post, one connection, its chat, exact-location
sharing, blocking and notifications. It checks that each control can be scrolled to
and tapped, not that nothing looks wrong.

Pseudolanguages are launch arguments for tests. Settings never offers them, and
they do not mean that a right-to-left language is supported.

## What has been reviewed

| Checked by | What |
|---|---|
| Software | Keys, arguments, plurals, the review record, hard-coded text in Swift, the XLIFF round trip, reachability at large text |
| A coding agent, December 2026 (#308) | All English and Spanish copy, read once in context |
| A person | Nothing yet: no Spanish speaker has reviewed the copy, and nobody has tried the app with VoiceOver or on a real phone |

The texts that a Spanish speaker should read first are listed in
[the handoff guide](README.md#for-the-spanish-reviewer).
