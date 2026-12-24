import { readFileSync } from 'node:fs';
import { createServer, type IncomingMessage } from 'node:http';
import type { PoolClient } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { AtClientError } from '@patchwork/at-client';
import { aidPostSchema } from '@patchwork/at-lexicons';
import type { LifecycleRepository } from '../db/lifecycle-repository.js';
import { createLifecycleService } from '../lifecycle-service.js';
import { AidPostCommandService } from '../records/aid-post-command-service.js';
import { authenticateRequest } from './authenticated-request.js';
import { PublicHttpError } from './error-response.js';
import { createIdempotentMutation, createProviderMutation } from './idempotent-mutation.js';
import { createLifecycleTransitionHandler } from './lifecycle-transition-handler.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    '../../../../packages/mobile-contracts/fixtures/' + name + '.json', import.meta.url,
), 'utf8'));
const post = fixture('authoring-post');
const requests = fixture('post-requests');
const refusals = fixture('post-refusals');
const actor = 'did:plc:alice';
const time = '2026-07-10T12:00:00.000Z';

const workflow = {
    postUri: post.uri, requesterDid: actor, currentStatus: 'open', updatedAt: time,
    timeline: [{ status: 'open', timestamp: time, actorDid: actor, actorRole: 'requester' }],
    publicStatus: 'open', publicCid: post.cid, publicSyncedAt: time, publicSyncState: 'synced',
};
const repository = {
    get: vi.fn(async () => workflow),
    transition: vi.fn(async () => ({ applied: true, transitionId: '1' })),
};
const records = {
    create: vi.fn(async (record: unknown) => ({ uri: post.uri, cid: post.cid, record: aidPostSchema.parse(record) })),
    get: vi.fn(async (uri: string) => ({ ...post, uri })),
    update: vi.fn(async (uri: string, _cid: string, record: unknown) => ({ uri, cid: 'bafy-edited', record: aidPostSchema.parse(record) })),
    delete: vi.fn(async () => undefined),
};
const review = vi.fn(async () => undefined);

describe('mobile post contracts', () => {
    const server = createServer();
    let origin: string;
    beforeAll(async () => {
        vi.stubEnv('NODE_ENV', 'test');
        vi.stubEnv('ATPROTO_SERVICE_DID', 'did:example:patchwork-test');
        vi.stubEnv('API_DATA_SOURCE', 'fixture');
        vi.stubEnv('API_PUBLIC_ORIGIN', 'https://patchwork.test');
        const { createAidPostHandler } = await import('../index.js');
        const authenticate = (request: IncomingMessage) => authenticateRequest(request, {
            resolveSession: async () => ({ did: actor }), resolveRole: async () => 'user',
        });
        const service = new AidPostCommandService(async () => records, undefined, undefined, { review });
        const handlers = [
            createAidPostHandler(authenticate, async () => service,
                createProviderMutation({ executeProvider: (_, effect) => effect() }),
                { executeRemote: (_, effect) => effect() }),
            createLifecycleTransitionHandler({
                authenticate,
                service: createLifecycleService(repository as unknown as LifecycleRepository,
                    async sourceUri => ({ sourceUri, sourceCid: post.cid, state: 'pending', retryAfterSeconds: 5 })),
                executeIdempotent: createIdempotentMutation(
                    { execute: (_, effect) => effect({} as PoolClient) }, 'commandId'),
            }),
        ];
        server.on('request', (request, response) => {
            const url = new URL(request.url ?? '/', origin);
            if (!handlers.some(handle => handle(request, response, url))) response.writeHead(404).end();
        });
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('No test port');
        origin = 'http://127.0.0.1:' + address.port;
    }, 30000);
    beforeEach(() => vi.clearAllMocks());
    afterAll(async () => {
        vi.unstubAllEnvs();
        await new Promise<void>(resolve => server.close(() => resolve()));
    });

    const send = (method: string, path: string, body: unknown) => fetch(origin + path, {
        method, body: JSON.stringify(body),
        headers: { authorization: 'Bearer member', 'content-type': 'application/json', 'idempotency-key': 'mobile-post-001' },
    });
    const create = () => send('POST', '/at/aid-posts', requests.createWithZip);
    const edit = (record: object = {}) => send('PUT', '/at/aid-posts', {
        uri: post.uri, expectedCid: post.cid,
        record: { ...post.record, location: { countryCode: 'US', countyId: '17031' }, updatedAt: time, ...record },
    });
    const close = () => send('POST', '/aid/post/transition', { postUri: post.uri, targetStatus: 'resolved', now: time });
    const refused = async (response: Response, name: string) => {
        expect({ status: response.status, code: ((await response.json()) as { error: { code: string } }).error.code }).toEqual(refusals[name]);
    };

    it.each(['createWithZip', 'createOfferWithCounty'])('accepts what the apps send: %s', async name => {
        const response = await send('POST', '/at/aid-posts', requests[name]);
        expect(response.status).toBe(201);
        const { record } = (await response.json()) as { record: { location: { precisionKm: number } } };
        expect(record).toMatchObject(requests[name]);
        expect(record.location.precisionKm).toBeGreaterThanOrEqual(1);
    });

    it('returns the owner lifecycle the apps read', async () => {
        const response = await fetch(origin + '/aid/post/lifecycle?postUri=' + encodeURIComponent(post.uri),
            { headers: { authorization: 'Bearer member' } });
        expect(response.status).toBe(200);
        expect(await response.json()).toEqual(fixture('post-lifecycle'));
    });

    it('edits, closes and deletes', async () => {
        const edited = await edit({ title: 'Fictional change' });
        expect(edited.status).toBe(200);
        expect(await edited.json()).toMatchObject({ uri: post.uri, record: { title: 'Fictional change' } });
        expect((await close()).status).toBe(200);
        const deleted = await send('DELETE', '/at/aid-posts', { uri: post.uri, expectedCid: post.cid });
        expect(deleted.status).toBe(204);
        expect(await deleted.text()).toBe('');
    });

    it('refuses with the listed codes', async () => {
        review.mockRejectedValueOnce(new PublicHttpError(422, 'SENSITIVE_DATA_REVIEW', 'Held for review.'));
        await refused(await create(), 'privateDetails');
        review.mockRejectedValueOnce(new PublicHttpError(503, 'SUBMISSION_SAFETY_UNAVAILABLE', 'Nothing was published.'));
        await refused(await create(), 'safetyUnavailable');
        expect(records.create).not.toHaveBeenCalled();
        records.create.mockRejectedValueOnce(new AtClientError('PDS_UNAVAILABLE', 'Unavailable.', { retryable: true }));
        records.get.mockRejectedValueOnce(new AtClientError('PDS_UNAVAILABLE', 'Unavailable.', { retryable: true }));
        await refused(await create(), 'providerUnavailable');
        records.update.mockRejectedValueOnce(new AtClientError('REVISION_CONFLICT', 'Changed.'));
        await refused(await edit(), 'staleEdit');
        await refused(await edit({ postType: 'offer' }), 'typeChanged');
        records.delete.mockRejectedValueOnce(new AtClientError('UNAUTHORIZED', 'Not the owner.'));
        await refused(await send('DELETE', '/at/aid-posts', { uri: post.uri, expectedCid: post.cid }), 'notTheOwner');
        repository.get.mockResolvedValueOnce({ ...workflow, currentStatus: 'triaged' });
        await refused(await close(), 'cannotClose');
        repository.transition.mockRejectedValueOnce(new PublicHttpError(409, 'PICKUP_HAS_ACTIVE_HELPERS', 'Active helpers.'));
        await refused(await close(), 'activeHelpers');
    });
});
