/**
 * The links that may open in the iOS app, in Apple's format: public listings, requests and
 * groups. Everything else stays in the browser. The Android app has the same list in its manifest.
 */
export const iosAppLinkComponents = [
    { '/': '/places/?*' },
    { '/': '/requests/view', '?': { uri: '?*' } },
    { '/': '/groups', '?': { group: '?*' } },
] as const;
