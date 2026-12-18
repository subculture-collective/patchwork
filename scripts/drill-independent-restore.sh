#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
export RESTIC_REPOSITORY=/var/lib/patchwork-recovery/repository
export RESTIC_PASSWORD_FILE=/etc/patchwork-recovery/password
tmp=$(mktemp -d /dev/shm/patchwork-drill.XXXXXXXX)
trap 'rm -rf "$tmp"' EXIT
restic dump "${1:-latest}" /patchwork.tar > "$tmp/patchwork.tar"
python3 "$(dirname "$0")/check-recovery-bundle.py" "$tmp/patchwork.tar" "$tmp"
bash "$(dirname "$0")/drill-staging-restore.sh" "$tmp"/*.dump
echo "End-to-end drill completed in $SECONDS seconds."
