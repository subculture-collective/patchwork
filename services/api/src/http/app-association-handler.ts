import type { IncomingMessage, ServerResponse } from 'node:http';
import { iosAppLinkComponents } from '@patchwork/shared';

/** Public identifiers of the phone apps. A missing pair means that app has no confirmed links yet. */
export interface AppAssociation {
    android?: { appId: string; certificates: readonly string[] };
    ios?: { teamId: string; bundleId: string };
}

/**
 * The two files a phone reads to confirm that an app may open this site's links. nginx serves
 * them under /.well-known/. Until the owner sets the identifiers both answer 404, and phones
 * keep opening links in the browser.
 */
export const createAppAssociationHandler = (association: AppAssociation) => (
    request: IncomingMessage, response: ServerResponse, requestUrl: URL,
): boolean => {
    if (request.method !== 'GET') return false;
    let body: unknown;
    if (requestUrl.pathname === '/pages/assetlinks') {
        body = association.android && [{
            relation: ['delegate_permission/common.handle_all_urls'],
            target: {
                namespace: 'android_app', package_name: association.android.appId,
                sha256_cert_fingerprints: association.android.certificates,
            },
        }];
    } else if (requestUrl.pathname === '/pages/apple-app-site-association') {
        body = association.ios && { applinks: { details: [{
            appIDs: [`${association.ios.teamId}.${association.ios.bundleId}`],
            components: iosAppLinkComponents,
        }] } };
    } else return false;
    response.writeHead(body ? 200 : 404, { 'content-type': 'application/json', 'cache-control': 'no-cache' });
    response.end(JSON.stringify(body ?? { error: { code: 'NOT_FOUND', message: 'No app is linked to this site.' } }));
    return true;
};
