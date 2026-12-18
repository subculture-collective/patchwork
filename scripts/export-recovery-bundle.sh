#!/usr/bin/env bash
# Runs on the source. Reserve stdout exclusively for the archive.
set -Eeuo pipefail
umask 077
cd /srv/backups/patchwork/rapid
shopt -s nullglob
archives=(patchwork_*.dump)
archive=${archives[-1]}
age=$(($(date +%s) - $(stat -c %Y "$archive")))
((age >= 0 && age < 300)) || { echo "No recent database snapshot" >&2; exit 1; }
sha256sum --status -c "$archive.sha256"
cd /var/lib/patchwork/releases
sha256sum --status -c current-artifact-digests.json.sha256
sha256sum --status -c previous-artifact-digests.json.sha256
cd /
paths=("srv/backups/patchwork/rapid/$archive"{,.sha256,.json}
    var/lib/patchwork/releases/{current,previous}-artifact-digests.json{,.sha256}
    srv/patchwork-public/source-refresh
    srv/runtime/docker/volumes/patchwork_patchwork-staging-object-data/_data/patchwork-staging-private-attachments)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
find "${paths[@]}" -type f -print0 | sort -z | xargs -0 sha256sum > "$tmp/SHA256SUMS"
tar -cf - "${paths[@]}" -C "$tmp" SHA256SUMS
