"""Check the iOS string catalog, its use in Swift and its reviewed translation fingerprints."""

import argparse
import hashlib
import json
from pathlib import Path
import plistlib
import re

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "apps/ios"
REVIEW = ROOT / "docs/localization/ios-review.json"
FORMAT = re.compile(r"%(?:([1-9][0-9]*)\$)?(lld|lf|@)")
PLURALS = {"zero", "one", "two", "few", "many", "other"}
KEY = re.compile(r"[a-z][A-Za-z0-9]*(?:\.[a-z][A-Za-z0-9]*)+(?: \0)*")
PROSE = re.compile(r"[^\W\d_]{2,},? +[^\W\d_]{2,}")

# Where a Swift literal is copy: the first argument of a view or of these modifiers and
# types, and any argument with one of these labels.
VISIBLE_CALLS = {
    "accessibilityHint", "accessibilityLabel", "accessibilityValue", "alert", "badge", "confirmationDialog",
    "help", "navigationSubtitle", "navigationTitle", "screenTitle",
}
VISIBLE_LABELS = {"description", "label", "message", "named", "prompt", "text", "title", "verbatim"}
NOT_VIEWS = {
    "AppStorage", "Color", "Data", "Image", "Logger", "NSPredicate", "Notification.Name", "Regex",
    "SceneStorage", "Selector", "UIImage", "URL",
}
# Where a literal is never copy, even when it looks like a key or a sentence.
INTERNAL_CALLS = {
    "accessibilityIdentifier", "assert", "assertionFailure", "debug", "error", "fatalError", "fault", "info",
    "notice", "precondition", "preconditionFailure", "warning",
}
INTERNAL_LABELS = {"forInfoDictionaryKey", "forKey", "identifier", "systemImage", "systemName"}
# AT Protocol record types are written like keys and are never copy.
RECORD_TYPES = "app.patchwork."


def canonical(catalog):
    """The layout Xcode writes, with sorted keys so parallel branches merge."""
    return json.dumps(catalog, indent=2, ensure_ascii=False, sort_keys=True, separators=(",", " : ")) + "\n"


def languages(app):
    project = (app / "Patchwork.xcodeproj/project.pbxproj").read_text()
    regions = re.search(r"knownRegions = \(([^)]*)\)", project)[1]
    return [region for region in re.findall(r"[\w-]+", regions) if region != "Base"]


def variants(localization):
    units = {"value": localization}
    if set(localization) == {"variations"}:
        if set(localization["variations"]) != {"plural"}:
            raise ValueError("Only plural variations are supported")
        units = localization["variations"]["plural"]
        if not units.keys() <= PLURALS or not {"one", "other"} <= units.keys():
            raise ValueError("Missing required one/other plural cases")
    result = {}
    for case, unit in units.items():
        if set(unit) != {"stringUnit"} or unit["stringUnit"]["state"] != "translated" or not unit["stringUnit"]["value"]:
            raise ValueError("Untranslated, empty or unsupported value")
        result[case] = unit["stringUnit"]["value"]
    return result


def specifiers(value):
    plain = value.replace("%%", "")
    if "%" in FORMAT.sub("", plain) or "{{" in plain:
        raise ValueError("Unsupported native format syntax")
    return FORMAT.findall(plain)


def arguments(value):
    result = {}
    for position, kind in specifiers(value):
        if not position:
            raise ValueError("Use explicit positional format arguments")
        if result.setdefault(position, kind) != kind:
            raise ValueError("Conflicting format argument types")
    return result


def fingerprint(values):
    return hashlib.sha256(json.dumps(values, sort_keys=True, ensure_ascii=False).encode()).hexdigest()


def inspect_catalog(path, locales):
    catalog = json.loads(path.read_text())
    if catalog["sourceLanguage"] != "en" or locales[0] != "en":
        raise ValueError("English is the source and fallback language")
    records = {locale: {} for locale in locales}
    for key, entry in catalog["strings"].items():
        try:
            if not entry.get("comment"):
                raise ValueError("Missing translator comment")
            if entry.get("extractionState") != "manual":
                raise ValueError("Mark the key as manual, or Xcode may remove it")
            if entry.get("localizations", {}).keys() != set(locales):
                raise ValueError(f"Missing or unregistered language, expected {locales}")
            values = {locale: variants(item) for locale, item in entry["localizations"].items()}
            source = values["en"]
            if entry.get("shouldTranslate") is False and any(value != source for value in values.values()):
                raise ValueError("Copy marked as not translatable differs between languages")
            # SwiftUI looks a key up with its argument types, for example "discovery.resultCount %lld".
            expected = {str(index): kind for index, (_, kind) in enumerate(specifiers(key), 1)}
            for locale, cases in values.items():
                if (cases.keys() == {"value"}) != (source.keys() == {"value"}):
                    raise ValueError(f"Plural in one language only: {locale}")
                if "value" not in cases and expected.get("1") != "lld":
                    raise ValueError("Plural quantity must be the first integer argument")
                if "value" not in cases and locale.split("-")[0] == "es" and "many" not in cases:
                    raise ValueError("Missing Spanish many plural case")
                if any(arguments(value) != expected for value in cases.values()):
                    raise ValueError(f"Format argument mismatch: {locale}")
                records[locale][key] = {"source": fingerprint(source), "translation": fingerprint(cases)}
        except ValueError as error:
            raise ValueError(f"{path.name}: {key}: {error}") from None
    return records


def literals(code):
    """Yield each Swift string literal as (text, called name, argument label, is first, line).

    An interpolated value is the character NUL in the text. Literals inside one are yielded too.
    """
    blank, found, position = [], [], 0
    token = re.compile(r'//[^\n]*|/\*|(#*)("""|")')
    while match := token.search(code, position):
        blank.append(code[position:match.start()])
        position = match.end()
        if match[0] == "/*":
            depth = 1
            while depth:
                edge = re.compile(r"/\*|\*/").search(code, position)
                if not edge:
                    raise ValueError("Unterminated comment")
                depth += 1 if edge[0] == "/*" else -1
                position = edge.end()
        elif match[2]:
            start, text, hashes = match.start(), [], match[1]
            part = re.compile(rf'{match[2]}{hashes}|\\{hashes}(.)|.', re.S)
            while True:
                piece = part.match(code, position)
                if not piece:
                    raise ValueError("Unterminated string")
                position = piece.end()
                if piece[0] == match[2] + hashes:
                    break
                if piece[1] != "(":
                    text.append(piece[0])
                    continue
                inside, end = position, interpolation_end(code, position)
                line = code.count("\n", 0, inside)
                found += [(*item[:4], item[4] + line) for item in literals(code[inside:end])]
                text.append("\0")
                position = end + 1
            found.append(("".join(text), *argument("".join(blank)), code.count("\n", 0, start) + 1))
            blank.append("_")
    return found


def interpolation_end(code, position):
    depth = 0
    while position < len(code):
        if code[position] == '"':
            # Skip a nested literal, which may contain parentheses and its own interpolation.
            position += 1
            while code[position] != '"':
                if code.startswith("\\(", position):
                    position = interpolation_end(code, position + 2)
                elif code[position] == "\\":
                    position += 1
                position += 1
        elif code[position] == "(":
            depth += 1
        elif code[position] == ")":
            if not depth:
                return position
            depth -= 1
        position += 1
    raise ValueError("Unterminated interpolation")


def argument(before):
    """What the end of `before` is an argument of: (called name, label, is first)."""
    depth, comma = 0, None
    for index in range(len(before) - 1, -1, -1):
        character = before[index]
        if character in ")]}":
            depth += 1
        elif character in "([{":
            if depth:
                depth -= 1
                continue
            if character != "(":
                break
            name = re.search(r"([\w.]*)\s*$", before[:index])[1]
            own = before[(index if comma is None else comma) + 1:]
            label = re.match(r"\s*(\w+)\s*:", own)
            return name if name[:1].isupper() else name.split(".")[-1], label and label[1], comma is None
        elif character == "," and not depth and comma is None:
            comma = index
    return None, None, False


def inspect_swift(app, keys):
    known = {FORMAT.sub("\0", key): key for key in keys}
    sections = {key.split(".")[0] for key in keys}
    used = set()
    for path in sorted((app / "Patchwork").rglob("*.swift")):
        for text, call, label, first, line in literals(path.read_text()):
            place = f"{path.relative_to(app)}:{line}: {text!r}"
            if call in INTERNAL_CALLS or label in INTERNAL_LABELS or text.startswith(RECORD_TYPES):
                continue
            if label == "localized" or call == "NSLocalizedString":
                raise ValueError(f"Uses the phone's language instead of the chosen one: {place}")
            visible = label in VISIBLE_LABELS or (
                first and not label and call and (call in VISIBLE_CALLS or (call[0].isupper() and call not in NOT_VIEWS)))
            if text in known and label != "verbatim":
                used.add(known[text])
            elif KEY.fullmatch(text) and (visible or text.split(".")[0] in sections):
                raise ValueError(f"Key is not in the catalog: {place}")
            elif PROSE.search(text) or (visible and re.match(r"[^/]*[^\W\d_]", text)):
                raise ValueError(f"Hard-coded visible/accessibility copy: {place}")
    if stale := keys - used:
        raise ValueError(f"Stale keys that no Swift file uses: {sorted(stale)}")


def inspect(app=APP):
    locales = languages(app)
    for path in (app / "Patchwork").glob("*.xcstrings"):
        if path.read_text() != canonical(json.loads(path.read_text())):
            raise ValueError(f"{path.name} is not sorted; run with --record-reviewed")
    records = inspect_catalog(app / "Patchwork/Localizable.xcstrings", locales)
    inspect_swift(app, set(records["en"]))
    # iOS reads the app name and the reasons for permission requests from this second catalog.
    info = plistlib.loads((app / "Patchwork/Info.plist").read_bytes())
    names = {key for key in info if key.endswith("UsageDescription") or key in {"CFBundleDisplayName", "CFBundleName"}}
    # The reasons for the exact location are in a dictionary, and iOS looks each up by its own key.
    names |= info.get("NSLocationTemporaryUsageDescriptionDictionary", {}).keys()
    found = inspect_catalog(app / "Patchwork/InfoPlist.xcstrings", locales)
    if found["en"].keys() != names:
        raise ValueError(f"Info.plist and InfoPlist.xcstrings differ: {sorted(names ^ found['en'].keys())}")
    return {locale: records[locale] | found[locale] for locale in locales}


def validate(app=APP, review=REVIEW):
    records = inspect(app)
    if json.loads(review.read_text())["resources"] != records:
        raise ValueError("Copy changed or needs translation review; read both languages, then run with --record-reviewed")
    return records


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--app", type=Path, default=APP, help="check another copy of apps/ios")
    parser.add_argument("--record-reviewed", action="store_true",
                        help="sort the catalog and record its copy after reading both languages")
    args = parser.parse_args()
    try:
        if args.record_reviewed:
            for path in args.app.glob("Patchwork/*.xcstrings"):
                path.write_text(canonical(json.loads(path.read_text())))
            record = json.loads(REVIEW.read_text())
            record["resources"] = inspect(args.app)
            REVIEW.write_text(json.dumps(record, indent=2, ensure_ascii=False, sort_keys=True) + "\n")
        else:
            validate(args.app)
    except ValueError as error:
        parser.exit(1, f"{error}\n")
    print("iOS native localization resources checked")


if __name__ == "__main__":
    main()
