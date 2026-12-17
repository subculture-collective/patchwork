import type { PoolClient } from 'pg';
import { createServer } from 'node:http';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import { createAuthorizationContext } from '../authorization-guard.js';
import type { CoordinationService } from '../coordination-service.js';
import { PublicHttpError } from './error-response.js';
import { createCoordinationHandler } from './coordination-handler.js';

describe('coordination HTTP identity boundary', () => {
    let origin: string;
    const client = {} as PoolClient;
    const createOffer = vi.fn();
    const updatePickupInTransaction = vi.fn();
    const listInbox = vi.fn();
    const decideOfferInTransaction = vi.fn();
    const transitionConnectionInTransaction = vi.fn();
    const service = {
        decideOfferInTransaction,
        transitionConnectionInTransaction,
        createOfferInTransaction: createOffer,
        updatePickupInTransaction,
        listInbox,
    } as unknown as CoordinationService;
    const actorDid = 'did:plc:coordination-session';
    const handler = createCoordinationHandler({
        service,
        authenticate: async () => ({
            sessionToken: 'opaque',
            session: { did: actorDid },
            principal: {
                did: actorDid,
                role: 'user',
                authorization: createAuthorizationContext(actorDid, 'user'),
            },
        }),
        executeIdempotent: async (_request, _actorDid, body, effect) =>
            effect(body as Record<string, unknown>, 'key', client),
    });
    let server: ReturnType<typeof createServer>;

    beforeAll(async () => {
        server = createServer((request, response) => {
            if (
                !handler(
                    request,
                    response,
                    new URL(request.url ?? '/', 'http://localhost'),
                )
            ) {
                response.writeHead(404).end();
            }
        });
        await new Promise<void>(resolve =>
            server.listen(0, '127.0.0.1', resolve),
        );
        const address = server.address();
        if (!address || typeof address === 'string') {
            throw new Error('server did not bind');
        }
        origin = `http://127.0.0.1:${address.port}`;
    });

    afterAll(async () => {
        await new Promise<void>((resolve, reject) =>
            server.close(error => (error ? reject(error) : resolve())),
        );
    });

    it('uses the command client for decisions and renders committed expiry conflicts', async () => {
        const body = { decision: 'accept', offerId: 'offer' };
        decideOfferInTransaction.mockResolvedValueOnce(new PublicHttpError(409, 'OFFER_EXPIRED', 'The offer has expired.'));
        const response = await fetch(`${origin}/coordination/offer-decisions`, {
            method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body),
        });
        expect(decideOfferInTransaction).toHaveBeenCalledWith(client, actorDid, body);
        expect(response.status).toBe(409);
        expect(await response.json()).toMatchObject({ error: { code: 'OFFER_EXPIRED', requestId: expect.any(String) } });

        const cancel = { connectionId: 'connection', action: 'cancel' };
        transitionConnectionInTransaction.mockResolvedValueOnce({ connection: cancel });
        const changed = await fetch(`${origin}/coordination/connections`, {
            method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(cancel),
        });
        expect(transitionConnectionInTransaction).toHaveBeenCalledWith(client, actorDid, cancel);
        expect(changed.status).toBe(200);
    });

    it('derives pickup ownership from the authenticated session', async () => {
        const body = {requestUri:'at://did:plc:requester/app.patchwork.aid.post/pickup',action:'set-capacity',helperCapacity:2};
        updatePickupInTransaction.mockResolvedValueOnce({pickup:body});
        const response = await fetch(`${origin}/coordination/pickups`,{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(body)});
        expect(response.status).toBe(200);
        expect(updatePickupInTransaction).toHaveBeenCalledWith(client,actorDid,body);
        expect(response.headers.get('cache-control')).toBe('no-store');
    });

    it('derives offer and inbox ownership from the session', async () => {
        const body = {
            requestUri:
                'at://did:plc:requester/app.patchwork.aid.post/help',
            note: 'Available.',
            offererDid: 'did:plc:hostile-browser',
            requesterDid: 'did:plc:hostile-browser',
        };
        createOffer.mockResolvedValueOnce({ offer: { id: 'offer' } });
        const response = await fetch(`${origin}/coordination/offers`, {
            method: 'POST',
            headers: { 'content-type': 'application/json' },
            body: JSON.stringify(body),
        });
        expect(response.status).toBe(201);
        expect(createOffer).toHaveBeenCalledWith(client, actorDid, body);

        listInbox.mockResolvedValueOnce({ items: [], unread: 0 });
        const inbox = await fetch(`${origin}/inbox?userDid=did:plc:hostile`);
        expect(inbox.status).toBe(200);
        expect(listInbox).toHaveBeenCalledWith(actorDid, false);
    });
});
