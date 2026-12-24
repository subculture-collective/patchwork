"""Export the Spanish translation with Xcode, change it and import it into a copy of the app.

Needs a Mac with Xcode. The checkout itself is not changed.
"""

from pathlib import Path
import json
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "scripts"))
import check_ios_localization as native  # noqa: E402

XLIFF = "urn:oasis:names:tc:xliff:document:1.2"
CHANGES = {"shell.browse": "Descubrir", "discovery.resultCount %lld|==|plural.one": "%1$lld hallazgo"}


def xcodebuild(app, *arguments):
    # The export compiles the app to find its strings.
    subprocess.run(["xcodebuild", *arguments, "-project", app / "Patchwork.xcodeproj"],
                   check=True, stdout=subprocess.DEVNULL)


def imported(app, package):
    xcodebuild(app, "-importLocalizations", "-localizationPath", package)
    catalog = app / "Patchwork/Localizable.xcstrings"
    catalog.write_text(native.canonical(json.loads(catalog.read_text())))


def main():
    with tempfile.TemporaryDirectory() as directory:
        app = Path(directory) / "ios"
        shutil.copytree(native.APP, app, ignore=shutil.ignore_patterns(".build", "DerivedData"))
        xcodebuild(app, "-exportLocalizations", "-localizationPath", directory, "-exportLanguage", "es")
        package = Path(directory) / "es.xcloc"
        path = package / "Localized Contents/es.xliff"
        ET.register_namespace("", XLIFF)
        tree = ET.parse(path)
        units = {unit.get("id"): unit for unit in tree.iter(f"{{{XLIFF}}}trans-unit")}
        keys = {unit.split("|==|")[0] for unit in units}
        print("Exported", sorted(units))
        expected = {key for key, entry in json.loads((app / "Patchwork/Localizable.xcstrings").read_text())["strings"].items()
                    if entry.get("shouldTranslate") is not False}
        if not expected <= keys or "app.title" in keys:
            raise SystemExit("The export does not hold exactly the translatable copy")

        imported(app, package)
        before = native.validate(app)
        print("An unchanged import matches the review record")

        for key, text in CHANGES.items():
            units[key].find(f"{{{XLIFF}}}target").text = text
        tree.write(path, encoding="unicode", xml_declaration=True)
        imported(app, package)
        after = native.inspect(app)
        changed = {(language, key) for language in after for key in after[language]
                   if after[language][key] != before[language][key]}
        if changed != {("es", key.split("|==|")[0]) for key in CHANGES}:
            raise SystemExit(f"The changed import altered {sorted(changed)}")
        print("A changed import altered only", sorted(changed))


if __name__ == "__main__":
    main()
