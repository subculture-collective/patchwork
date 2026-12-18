"""Exercise recovery checks with synthetic data only."""
import hashlib
import io
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest

CHECK = Path(__file__).with_name("check-recovery-bundle.py")
DUMP = "srv/backups/patchwork/rapid/patchwork_20261218_045358.dump"
BUCKET = "srv/runtime/docker/volumes/patchwork_patchwork-staging-object-data/_data/patchwork-staging-private-attachments"


class BundleTest(unittest.TestCase):
    def run_check(self, damage=None, omit=None):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            bundle = root / "bundle.tar"
            with tarfile.open(bundle, "w") as tar:
                folder = tarfile.TarInfo(BUCKET)
                folder.type = tarfile.DIRTYPE
                tar.addfile(folder)
                manifest = []
                for name in [DUMP, DUMP + ".sha256", BUCKET + "/sample",
                             "srv/patchwork-public/source-refresh/raw/example",
                             "var/lib/patchwork/releases/current-artifact-digests.json",
                             "var/lib/patchwork/releases/previous-artifact-digests.json"]:
                    if name == omit:
                        continue
                    data = b"example"
                    manifest.append(hashlib.sha256(data).hexdigest() + "  " + name)
                    entry = tarfile.TarInfo(name)
                    entry.size = len(data)
                    entry.mtime = 1234567890
                    tar.addfile(entry, io.BytesIO(b"changed" if name == damage else data))
                checksums = "\n".join(manifest).encode()
                entry = tarfile.TarInfo("SHA256SUMS")
                entry.size = len(checksums)
                tar.addfile(entry, io.BytesIO(checksums))
            result = subprocess.run([sys.executable, CHECK, bundle, root], capture_output=True)
            if damage or omit:
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((root / Path(DUMP).name).exists())
            else:
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual((root / Path(DUMP).name).stat().st_mtime, 1234567890)
                self.assertFalse((root / BUCKET).exists())

    def test_valid(self):
        self.run_check()

    def test_changed_attachment(self):
        self.run_check(damage=BUCKET + "/sample")

    def test_missing_dump(self):
        self.run_check(omit=DUMP)

    def test_missing_source_evidence(self):
        self.run_check(omit="srv/patchwork-public/source-refresh/raw/example")


if __name__ == "__main__":
    unittest.main()
