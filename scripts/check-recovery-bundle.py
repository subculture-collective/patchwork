"""Check each file without extracting untrusted paths from the source host."""
import hashlib
import os
from pathlib import Path
import re
import sys
import tarfile

bucket = "srv/runtime/docker/volumes/patchwork_patchwork-staging-object-data/_data/patchwork-staging-private-attachments"
seen = {}
expected = {}
dump = None
with tarfile.open(sys.argv[1], "r:") as archive:
    for member in archive:
        if member.isdir():
            continue
        if not member.isfile() or member.name in seen:
            raise ValueError("Unexpected archive entry")
        with archive.extractfile(member) as data:
            if member.name == "SHA256SUMS":
                if expected:
                    raise ValueError("Duplicate manifest")
                for line in data:
                    digest, name = line.decode().rstrip("\n").split("  ", 1)
                    expected[name] = digest
                continue
            checksum = hashlib.sha256()
            while chunk := data.read(1024 * 1024):
                checksum.update(chunk)
            seen[member.name] = checksum.hexdigest()
        if re.fullmatch(r"srv/backups/patchwork/rapid/patchwork_\d{8}_\d{6}\.dump", member.name):
            if dump or not member.size:
                raise ValueError("Invalid database archive")
            dump = member.name
    if not dump or seen != expected or dump + ".sha256" not in seen:
        raise ValueError("Missing archive or checksum mismatch")
    if bucket not in archive.getnames() or not any(k.startswith("srv/patchwork-public/source-refresh/") for k in seen):
        raise ValueError("Missing attachment bucket or source evidence")
    for role in ("current", "previous"):
        if f"var/lib/patchwork/releases/{role}-artifact-digests.json" not in seen:
            raise ValueError("Missing release evidence")
    if len(sys.argv) == 3:
        for name in (dump, dump + ".sha256"):
            with archive.extractfile(name) as data, (Path(sys.argv[2]) / Path(name).name).open("xb") as out:
                while chunk := data.read(1024 * 1024):
                    out.write(chunk)
            timestamp = archive.getmember(name).mtime
            os.utime(Path(sys.argv[2]) / Path(name).name, (timestamp, timestamp))
print(f"Verified {len(seen)} recovery files")
