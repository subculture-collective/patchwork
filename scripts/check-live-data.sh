#!/usr/bin/env bash
# Fail when Patchwork's API is down or its indexer has fallen behind.
#
# /health/ready answers 200 only while the API serves data at most
# API_MAX_PROJECTION_LAG_SECONDS old, so one request covers both. A deploy
# restarts the containers, so only several failures in a row count.
set -euo pipefail

url=${PATCHWORK_READY_URL:?Set PATCHWORK_READY_URL to the API /health/ready address.}
attempts=${PATCHWORK_READY_ATTEMPTS:-4}
delay=${PATCHWORK_READY_DELAY_SECONDS:-30}

for ((attempt = 1; attempt <= attempts; attempt++)); do
    if answer=$(curl -sS --max-time 10 -w '\nHTTP %{http_code}' "$url" 2>&1) &&
        [[ "${answer##*HTTP }" == 200 ]]; then
        echo 'Patchwork is up and its data is current.'
        exit 0
    fi
    ((attempt == attempts)) || sleep "$delay"
done

echo "Patchwork failed $attempts checks in a row. Last answer: ${answer//$'\n'/ }" >&2
exit 1
