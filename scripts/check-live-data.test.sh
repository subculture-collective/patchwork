#!/usr/bin/env bash
set -euo pipefail

script="$(cd "$(dirname "$0")" && pwd)/check-live-data.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# A curl stand-in that answers with the next line of $work/answers.
cat > "$work/curl" <<'STUB'
#!/usr/bin/env bash
dir=$(dirname "$0")
answer=$(head -n 1 "$dir/answers")
sed -i 1d "$dir/answers"
[[ "$answer" != down ]] || { echo 'curl: (7) Failed to connect' >&2; exit 7; }
printf '{"status":"x"}\nHTTP %s' "$answer"
STUB
chmod +x "$work/curl"

check() {
    printf '%s\n' "$@" > "$work/answers"
    PATH="$work:$PATH" PATCHWORK_READY_URL=http://ready.test PATCHWORK_READY_ATTEMPTS=3 \
        PATCHWORK_READY_DELAY_SECONDS=0 bash "$script" > "$work/out" 2>&1
}

check 200
check down 503 200
if check 503 503 503 200; then echo 'Three failures in a row must fail.' >&2; exit 1; fi
grep -q '503' "$work/out"
if check down down down 200; then echo 'An unreachable API must fail.' >&2; exit 1; fi
grep -q 'Failed to connect' "$work/out"
echo 'check-live-data: ok'
