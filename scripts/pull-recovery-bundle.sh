#!/usr/bin/env bash
# The development host owns the password and encrypted repository. No shell credentials
# or repository access are sent to the application host.
set -Eeuo pipefail
umask 077
export RESTIC_REPOSITORY=/var/lib/patchwork-recovery/repository
export RESTIC_PASSWORD_FILE=/etc/patchwork-recovery/password
export RESTIC_CACHE_DIR=/var/lib/patchwork-recovery/cache
case "${1:-}" in
    backup)
        tmp=$(mktemp -d /dev/shm/patchwork.XXXXXXXX)
        trap 'rm -rf "$tmp"' EXIT
        runuser -u onnwee -- ssh -T -o BatchMode=yes -o ConnectTimeout=10 nuc sudo -n bash -s \
            < /usr/local/lib/patchwork-recovery/export-recovery-bundle.sh > "$tmp/patchwork.tar"
        python3 /usr/local/lib/patchwork-recovery/check-recovery-bundle.py "$tmp/patchwork.tar"
        restic backup --quiet --tag patchwork --stdin-filename patchwork.tar --stdin < "$tmp/patchwork.tar"
        ;;
    prune)
        restic forget --tag patchwork --keep-within 7d --prune --max-unused 0
        ;;
    *) exit 2 ;;
esac
