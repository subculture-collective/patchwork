"""Check that the iOS and Android apps say the same thing under the same key, in every language.

A key that only one app has is fine. A wanted difference is listed below with its reason.
"""

import json
from pathlib import Path
import re

import check_android_localization as android
import check_ios_localization as ios
from mobile_localization import android_name

CATALOG = ios.APP / "Patchwork/Localizable.xcstrings"
# The catalog of an iOS app without this key is older than the audit that made the apps agree (#308).
FIRST_SHARED = "settings_language_help"
WANTED = {
    "Each system names its permissions and settings in its own way.": {
        "location_settings_help", "location_share_about", "location_trouble_approximate", "location_trouble_off",
        "location_trouble_refused", "travel_location_denied"},
    "Notifications arrive through Apple on one and through Google on the other.": {"notifications_phone_explained"},
    "iOS shares the export and then deletes its copy. Android writes it to a file the person chose.": {
        "privacy_export_file", "privacy_export_incomplete", "privacy_export_interrupted", "privacy_export_leftover"},
    "iOS shows the value beside the label. Android puts both in one text.": {
        "discovery_capabilities", "discovery_page", "moderation_change", "shell_environment", "shell_version"},
    "The editors number, repeat and remove their rows differently.": {
        "service_editor_date_number", "service_editor_day", "service_editor_remove_confirm",
        "service_editor_remove_opening", "service_editor_remove_weekly"},
    "The confirmation names the file on iOS and is a dialog titled with it on Android.": {
        "attachments_delete_explained"},
    "Android names the other person here. iOS names them above.": {"location_sending"},
    "During a pause the iOS form stays open. Android closes it.": {"safety_posting_paused"},
    "Only iOS empties the password fields when the app goes to the background.": {"signup_password_help"},
}


def ios_copy(path=CATALOG):
    """The texts by Android name, with arguments as {1s} for a text and {1n} for a number."""
    result = {}
    for key, entry in json.loads(path.read_text())["strings"].items():
        # A catalog key is the shared ID, and then its argument types.
        name = android_name(key.split(" ")[0])
        if name in result:
            raise ValueError(f"Two iOS keys share an Android name: {name}")
        result[name] = {locale: {case: plain(value) for case, value in ios.variants(item).items()}
                        for locale, item in entry["localizations"].items()}
    return result


def android_copy(app=android.APP):
    source, spanish = (android.catalog(app / f"res/{folder}") for folder in ("values", "values-es"))
    return {name: {locale: {case: plain(unescaped(value)) for case, value in android.variants(element).items()}
                   for locale, element in {"en": source[name], "es": spanish.get(name, source[name])}.items()}
            for name in source}


def unescaped(value):
    return re.sub(r"\\(.)", lambda match: {"n": "\n", "t": "\t"}.get(match[1], match[1]), value)


def plain(value):
    return re.sub(r"%([1-9])\$(lld|lf|@|[sd])", lambda match: "{%s%s}" % (
        match[1], "s" if match[2] in "@s" else "n"), value).replace("%%", "%")


def compare(ios_texts, android_texts, wanted=None):
    """The shared keys whose copy differs without a listed reason, and the listed ones that no longer differ."""
    listed = set().union(*(WANTED if wanted is None else wanted).values())
    shared = ios_texts.keys() & android_texts.keys()
    different = {name for name in shared if ios_texts[name] != android_texts[name]}
    return sorted(different - listed), sorted((listed & shared) - different)


def main():
    ios_texts, android_texts = ios_copy(), android_copy()
    if FIRST_SHARED not in ios_texts:
        print("Shared copy not compared: this iOS app is older than the audit of #308")
        return
    different, stale = compare(ios_texts, android_texts)
    for name in different:
        print(name, "\n  iOS:    ", ios_texts[name], "\n  Android:", android_texts[name])
    if different or stale:
        raise SystemExit("Make both apps say the same, or list the difference and its reason in this script."
                         + (f" No longer different: {', '.join(stale)}" if stale else ""))
    print(f"{len(ios_texts.keys() & android_texts.keys())} texts agree between iOS and Android")


if __name__ == "__main__":
    main()
