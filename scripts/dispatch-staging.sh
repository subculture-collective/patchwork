#!/usr/bin/env bash
# Dispatch the existing protected release only after exact-main push CI passes.
set -Eeuo pipefail

: "${GITEA_TOKEN:?Set GITEA_TOKEN}"
: "${GITHUB_SHA:?Set GITHUB_SHA}"
[[ "${GITHUB_EVENT_NAME:-}" == push && "${GITHUB_REF:-}" == refs/heads/main ]] || {
    echo 'Automatic deployment requires a push to main.' >&2
    exit 1
}
[[ "${SOURCE_SHA:-}" == "$GITHUB_SHA" ]] || {
    echo 'Deployment source must match this CI commit.' >&2
    exit 1
}

[[ "${GITHUB_SERVER_URL:-}" == https://git.subcult.tv &&
   "${GITHUB_REPOSITORY:-}" == subculture-collective/patchwork ]] || exit 1

# A newer main commit's own push CI deploys it, so a commit that main has moved
# past has nothing to dispatch. Only a commit in main's recent history counts as
# superseded; any other mismatch still fails in verify-gitea-source.sh.
api="$GITHUB_SERVER_URL/api/v1/repos/$GITHUB_REPOSITORY"
request=(curl --fail --silent --show-error --connect-timeout 10 --max-time 30
    -H "Authorization: token $GITEA_TOKEN")
main_sha=$("${request[@]}" "$api/branches/main" | jq -er '.commit.id')
if [[ "$main_sha" =~ ^[0-9a-f]{40}$ && "$main_sha" != "$SOURCE_SHA" ]]; then
    history=$("${request[@]}" "$api/commits?sha=$main_sha&limit=50&stat=false&verification=false&files=false")
    if jq -e --arg sha "$SOURCE_SHA" 'type == "array" and any(.[]; .sha == $sha)' <<< "$history" >/dev/null; then
        echo "Superseded: main is now $main_sha, whose own CI run deploys it. Nothing to dispatch for $SOURCE_SHA."
        exit 0
    fi
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
bash "$script_dir/verify-gitea-source.sh"
payload=$(jq -cn --arg sha "$SOURCE_SHA" '{ref:"main",inputs:{source_sha:$sha}}')
curl --fail --silent --show-error --connect-timeout 10 --max-time 30 \
    --request POST \
    --header "Authorization: token $GITEA_TOKEN" \
    --header 'Content-Type: application/json' \
    --data "$payload" \
    "$GITHUB_SERVER_URL/api/v1/repos/$GITHUB_REPOSITORY/actions/workflows/deploy-staging.yml/dispatches"
echo "Requested protected staging deployment for $SOURCE_SHA."
