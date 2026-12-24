import { readFileSync } from 'node:fs';
import type { IncomingMessage, ServerResponse } from 'node:http';
import { describe, expect, it, vi } from 'vitest';
import { createAppAssociationHandler, type AppAssociation } from './app-association-handler.js';

const get = (association: AppAssociation, path: string, method = 'GET') => {
    const response = { writeHead: vi.fn(), end: vi.fn() };
    const handled = createAppAssociationHandler(association)(
        { method } as IncomingMessage, response as unknown as ServerResponse, new URL(path, 'http://localhost'));
    return { handled, status: response.writeHead.mock.calls[0]?.[0], headers: response.writeHead.mock.calls[0]?.[1],
        body: response.end.mock.calls[0] && JSON.parse(response.end.mock.calls[0][0] as string) };
};
const certificate = Array(32).fill('AB').join(':');

describe('app association files', () => {
    it('answers 404 until the identifiers are set', () => {
        for (const path of ['/pages/assetlinks', '/pages/apple-app-site-association']) {
            expect(get({}, path)).toMatchObject({ handled: true, status: 404 });
        }
        // One app does not switch the other on.
        expect(get({ android: { appId: 'org.example.app', certificates: [certificate] } }, '/pages/apple-app-site-association').status).toBe(404);
    });

    it('names the Android app and its signing certificates', () => {
        const result = get({ android: { appId: 'org.example.app', certificates: [certificate] } }, '/pages/assetlinks');
        expect(result).toMatchObject({ status: 200, headers: { 'content-type': 'application/json' } });
        expect(result.body).toEqual([{ relation: ['delegate_permission/common.handle_all_urls'],
            target: { namespace: 'android_app', package_name: 'org.example.app', sha256_cert_fingerprints: [certificate] } }]);
    });

    it('gives the iOS app only listing, request and group links', () => {
        const result = get({ ios: { teamId: 'ABCDE12345', bundleId: 'org.example.app' } }, '/pages/apple-app-site-association');
        expect(result).toMatchObject({ status: 200, headers: { 'content-type': 'application/json' } });
        const [details] = result.body.applinks.details;
        expect(details.appIDs).toEqual(['ABCDE12345.org.example.app']);
        expect(details.components.map((component: Record<string, string>) => component['/']))
            .toEqual(['/places/?*', '/requests/view', '/groups']);
    });

    it('leaves other paths and methods alone', () => {
        expect(get({}, '/pages/place').handled).toBe(false);
        expect(get({}, '/pages/assetlinks', 'POST').handled).toBe(false);
    });

    it('is served by the web address without a redirect', () => {
        const nginx = readFileSync(new URL('../../../../docker/nginx/patchwork-web.conf', import.meta.url), 'utf8');
        for (const [file, page] of [['assetlinks.json', 'assetlinks'], ['apple-app-site-association', 'apple-app-site-association']]) {
            expect(nginx).toMatch(new RegExp(`location = /\\.well-known/${file!.replace('.', '\\.')} \\{[^}]*/pages/${page};`, 'u'));
        }
    });
});
