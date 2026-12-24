"""Check that the iOS privacy manifest names the required-reason APIs the app uses, and no others, and its push token."""

import argparse
from pathlib import Path
import plistlib
import re

APP = Path(__file__).resolve().parents[1] / "apps/ios"
# The names in Apple's lists, from "Describing use of required reason API", and the
# SwiftUI wrapper that reads UserDefaults. The linked packages bring their own manifests.
APIS = {
    "UserDefaults": "UserDefaults NSUserDefaults AppStorage",
    "FileTimestamp": "creationDate modificationDate fileModificationDate contentModificationDate creationDateKey "
    "contentModificationDateKey getattrlist getattrlistbulk fgetattrlist getattrlistat stat fstat fstatat lstat",
    "SystemBootTime": "systemUptime mach_absolute_time",
    "DiskSpace": "volumeAvailableCapacityKey volumeAvailableCapacityForImportantUsageKey "
    "volumeAvailableCapacityForOpportunisticUsageKey volumeTotalCapacityKey systemFreeSize systemSize "
    "statfs statvfs fstatfs fstatvfs getattrlist fgetattrlist getattrlistat",
    "ActiveKeyboards": "activeInputModes",
}
# Asks Apple for the token that the server then stores.
PUSH = "registerForRemoteNotifications"


def validate(app):
    manifest = plistlib.loads((app / "Patchwork/PrivacyInfo.xcprivacy").read_bytes())
    declared = {entry["NSPrivacyAccessedAPIType"].removeprefix("NSPrivacyAccessedAPICategory")
                for entry in manifest["NSPrivacyAccessedAPITypes"] if entry["NSPrivacyAccessedAPITypeReasons"]}
    collected = {entry["NSPrivacyCollectedDataType"] for entry in manifest["NSPrivacyCollectedDataTypes"]}
    used = {}
    push = False
    for path in sorted((app / "Patchwork").rglob("*")):
        if path.suffix in {".swift", ".m", ".mm", ".c", ".h"}:
            code = re.sub(r"(?m)^\s*//.*", "", path.read_text())
            push = push or re.search(rf"\b{PUSH}\b", code) is not None
            for category, names in APIS.items():
                found = re.search(rf"\b({'|'.join(names.split())})\b", code)
                if found:
                    used.setdefault(category, f"{found[1]} in {path.relative_to(app)}")
    errors = [f"{category} is used ({used[category]}) but has no reason in PrivacyInfo.xcprivacy"
              for category in sorted(used.keys() - declared)]
    errors += [f"{category} is in PrivacyInfo.xcprivacy but nothing uses it" for category in sorted(declared - used.keys())]
    if push != ("NSPrivacyCollectedDataTypeDeviceID" in collected):
        errors.append(f"DeviceID must be in PrivacyInfo.xcprivacy exactly when the app calls {PUSH}")
    if errors:
        raise ValueError("\n".join(errors))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--app", type=Path, default=APP, help="check another copy of apps/ios")
    args = parser.parse_args()
    try:
        validate(args.app)
    except ValueError as error:
        parser.exit(1, f"{error}\n")
    print("iOS privacy manifest checked")


if __name__ == "__main__":
    main()
