from pathlib import Path
import shutil
import tempfile
import unittest

import check_ios_privacy as privacy


class IosPrivacyTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.app = Path(directory.name) / "ios"
        shutil.copytree(privacy.APP / "Patchwork", self.app / "Patchwork")

    def refuses(self, body, message):
        (self.app / "Patchwork/Extra.swift").write_text(body)
        with self.assertRaisesRegex(ValueError, message):
            privacy.validate(self.app)

    def test_maintained_manifest_matches_the_app(self):
        privacy.validate(self.app)

    def test_undeclared_use_fails(self):
        self.refuses("let up = ProcessInfo.processInfo.systemUptime\n", "SystemBootTime is used .systemUptime in")

    def test_category_nothing_uses_fails(self):
        for path in self.app.rglob("*.swift"):
            path.write_text(path.read_text().replace("UserDefaults", "Store").replace("AppStorage", "Stored"))
        self.refuses("", "UserDefaults is in PrivacyInfo.xcprivacy but nothing uses it")

    def test_push_token_must_be_declared(self):
        manifest = self.app / "Patchwork/PrivacyInfo.xcprivacy"
        manifest.write_text(manifest.read_text().replace("DataTypeDeviceID", "DataTypeProductInteraction"))
        self.refuses("", "DeviceID must be in PrivacyInfo.xcprivacy")

    def test_a_comment_is_not_a_use(self):
        (self.app / "Patchwork/Extra.swift").write_text("    /// Unlike statfs, this asks for nothing.\n")
        privacy.validate(self.app)


if __name__ == "__main__":
    unittest.main()
