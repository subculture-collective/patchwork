# Android localization

The copy is in `apps/android/app/src/main/res/values/` (English) and `values-es/`
(Spanish). `strings.xml` has the shell, sign-in and Browse; every later feature has its
own `strings_<feature>.xml` in both folders. A key may appear in one file only.

## Language choice

Settings offers System default and the languages in `res/xml/locales_config.xml`. The
choice uses [Android's per-app language](https://developer.android.com/guide/topics/resources/app-languages),
so Android 13 and later show it in the system settings too. On older versions AppCompat
stores it. It is not sent to the server; the screen says that notifications and emails
follow the language saved in the account.

With System default, a phone in another language gets the English copy.

To add a language, add its folder and its entry in `locales_config.xml`, translate every
key and record the review. No screen changes.

## Dates, times and numbers

Use `displayTime`, `displayDate` and `displayLocale` from `ui/Controls.kt`. They take the
app's language and keep the phone's region, calendar and clock, so an app in Spanish on a
phone set to English (United States) uses Spanish month names in the style of the United
States. `displayLocale(app, phone)` is the rule, with unit tests.

Two limits remain. On a phone in a language that the app lacks, System default shows
English copy with dates in the phone's language. Counts in plurals are written without a
thousands separator.

## Checks

```sh
rtk proxy python3 -B scripts/check_android_localization.py
rtk proxy python3 -B -m unittest discover -s scripts -p 'test_android_localization.py'
```

The check fails on:

- a key without its translation, or in two files;
- different arguments or missing plural cases;
- visible or accessibility text written in Kotlin instead of the XML;
- copy that differs from its review record.

It reads Kotlin as text, so it cannot see copy that arrives through a variable.

`android-review/` has one record per XML file with hashes of the copy. After changing
copy, read both languages in context, then run the check with `--record-reviewed`. Do not
run it only to silence a failure. The record says that the copy was read, not that a
Spanish speaker approved it.

The server's own text is shown only where the app has no words for it: the message of a
planned pause, an unknown reason for a suggestion, and the reason codes in a moderator's
queue.

## Exchange with a translator

Send the English and Spanish XML files with [the glossary](README.md#glossary). Keep the
keys, and the arguments such as `%1$s`. Spanish plurals need `one`, `many` and `other`.
Put the returned files in place, read the diff, look at the affected screens and record
the review. `test_native_xml_translator_round_trip` does the exchange with every file and
an XML editor, without changing a text.

## Layout tests

`LocalizationLayoutTest.kt` and `CriticalScreensLayoutTest.kt` draw the screens at 320 dp
and 200% text in Android's lengthened (`en-XA`) and right-to-left (`ar-XB`)
pseudolanguages: the shell, Home with its help lines, Browse, a listing, sign-in, consent,
writing a post, the inbox, one connection, a chat, exact-location sharing, reporting and
blocking, and notifications. They check that every control can be reached, stays on the
screen and shows its whole text. The journeys of most features do the same in Spanish.
Dialogs are windows of their own and keep the phone's language in these tests.

Pseudolanguages exist in Debug builds only, and Settings never offers them. They do not
mean that a right-to-left language is supported.

## What has been reviewed

| Checked by | What |
|---|---|
| Software | Keys, arguments, plurals, the review records, hard-coded text in Kotlin, the XML round trip, agreement with iOS |
| A coding agent, December 2026 (#308) | All English and Spanish copy, read once in context |
| A person | Nothing yet: no Spanish speaker has reviewed the copy, and nobody has tried the app with TalkBack |

The texts that a Spanish speaker should read first are in
[the guide](README.md#for-the-spanish-reviewer).
