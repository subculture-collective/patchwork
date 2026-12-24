"""Import a translator's .xcloc package with Xcode, without losing plural cases. Needs a Mac with Xcode.

English has no "many" plural. Xcode exports the Spanish one but drops it on import (seen with 16.4 and
26.3), so this puts it back from the package.
"""

from pathlib import Path
import argparse
import json
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "scripts"))
import check_ios_localization as native  # noqa: E402

XLIFF = "urn:oasis:names:tc:xliff:document:1.2"


def xcodebuild(app, *arguments):
    # The export compiles the app to find its strings.
    subprocess.run(["xcodebuild", *arguments, "-project", app / "Patchwork.xcodeproj"],
                   check=True, stdout=subprocess.DEVNULL)


def restore_plurals(app, xliff):
    """Add the plural cases that are translated in the package but missing from the catalogs. Returns their ids."""
    restored = []
    catalogs = {path: json.loads(path.read_text()) for path in (app / "Patchwork").glob("*.xcstrings")}
    for file in ET.parse(xliff).iter(f"{{{XLIFF}}}file"):
        for unit in file.iter(f"{{{XLIFF}}}trans-unit"):
            key, _, case = unit.get("id").partition("|==|plural.")
            target = unit.find(f"{{{XLIFF}}}target")
            if not case or target is None or not target.text or target.get("state", "translated") != "translated":
                continue
            for catalog in catalogs.values():
                translation = catalog["strings"].get(key, {}).get("localizations", {}).get(file.get("target-language"), {})
                cases = translation.get("variations", {}).get("plural")
                if cases is not None and case not in cases:
                    cases[case] = {"stringUnit": {"state": "translated", "value": target.text}}
                    restored.append(unit.get("id"))
    for path, catalog in catalogs.items():
        path.write_text(native.canonical(catalog))
    return restored


def import_package(app, package):
    xcodebuild(app, "-importLocalizations", "-localizationPath", package)
    for xliff in sorted((package / "Localized Contents").glob("*.xliff")):
        print("Put back after Xcode's import:", restore_plurals(app, xliff))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package", type=Path, help="the translated .xcloc package")
    import_package(native.APP, parser.parse_args().package)
