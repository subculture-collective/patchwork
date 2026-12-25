#!/bin/sh
set -eu
if [ "${CONFIGURATION:-}" = Release ]; then
    case "${PATCHWORK_BUNDLE_ID:-}" in
        ''|org.example.*) echo 'Release requires an explicitly owned PATCHWORK_BUNDLE_ID.' >&2; exit 1 ;;
    esac
    case "${PATCHWORK_API_BASE_URL:-}" in
        https://*) ;;
        *) echo 'Release requires an explicit HTTPS PATCHWORK_API_BASE_URL.' >&2; exit 1 ;;
    esac
    case "${PATCHWORK_WEB_ORIGIN:-}" in
        https://*) ;;
        *) echo 'Release requires an explicit HTTPS PATCHWORK_WEB_ORIGIN.' >&2; exit 1 ;;
    esac
fi
# Phone notifications and website links are both off, or both set and right.
if [ -n "${PATCHWORK_PUSH_ENVIRONMENT:-}${PATCHWORK_LINK_HOST:-}" ]; then
    case "${PATCHWORK_PUSH_ENVIRONMENT:-}" in
        development|production) ;;
        *) echo 'PATCHWORK_PUSH_ENVIRONMENT must be development or production when PATCHWORK_LINK_HOST is set.' >&2; exit 1 ;;
    esac
    if [ "${CONFIGURATION:-}" = Release ] && [ "$PATCHWORK_PUSH_ENVIRONMENT" != production ]; then
        echo 'Release requires PATCHWORK_PUSH_ENVIRONMENT=production.' >&2; exit 1
    fi
    case "${PATCHWORK_LINK_HOST:-}" in
        ''|*[!a-z0-9.-]*) echo 'PATCHWORK_LINK_HOST must be a host name in lower case, without a scheme, port or path.' >&2; exit 1 ;;
    esac
    if [ "${PATCHWORK_WEB_ORIGIN:-}" != "https://$PATCHWORK_LINK_HOST" ]; then
        echo 'PATCHWORK_LINK_HOST must be the host of an HTTPS PATCHWORK_WEB_ORIGIN.' >&2; exit 1
    fi
fi
