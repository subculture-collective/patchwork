import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { authenticateRequest } from './http/authenticated-request.js';
import { createProviderLinkHandler } from './http/provider-link-handler.js';
import { createSignupInviteHandler } from './http/signup-invite-handler.js';
import { createSupportHandler } from './http/support-handler.js';
import { PaymentModerationService } from './payments/payment-moderation-service.js';
import { ProviderLinkService } from './provider-link-service.js';
import { SignupInviteService } from './signup-invite-service.js';

const fixture = (name: string) => JSON.parse(readFileSync(
    new URL(`../../../packages/mobile-contracts/fixtures/admin-tools-${name}.json`, import.meta.url), 'utf8'));
const requests = fixture('requests');
const refusals = fixture('refusals');
const decided = fixture('decided');
const did = (name: string) => `did:plc:fictional${name}`;
const uuid = (index: number) => `00000000-0000-4000-8000-${String(index).padStart(12, '0')}`;
const [suspended, active, onboarding, closed] = [uuid(21), uuid(22), uuid(23), uuid(24)];
const listing: string = requests.createLink.resourceUri;
const missing = uuid(99);
const hour = 60 * 60 * 1_000;

/** Fixed times, IDs and secrets, so a response can be compared with a fixture. A new ID keeps its number within a body. */
const scrub = (body: unknown): unknown => {
    const ids: string[] = [];
    return JSON.parse(JSON.stringify(body), (key, value) => {
        if (typeof value !== 'string') return value;
        if (key === 'expiresAt') return Date.parse(value) > Date.now() ? '2027-12-01T12:00:00.000Z' : '2026-11-02T12:00:00.000Z';
        if (/At$/.test(key)) return '2026-11-01T12:00:00.000Z';
        if (key === 'token') return value.replace(/^[0-9a-f]{64}$/, '0'.repeat(64));
        if (key === 'url') return value.replace(/=[A-Za-z0-9_-]{43}$/, '=fictional-invitation-that-opens-nothing-000');
        if (!/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value) || value.startsWith('00000000-')) return value;
        if (!ids.includes(value)) ids.push(value);
        return uuid(ids.indexOf(value) + 1);
    });
};

describe('native admin tools HTTP contracts', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL, max: 5 });
    const invitations = new SignupInviteService(pool);
    const links = new ProviderLinkService(pool);
    // Each token names the fictional account it signs in.
    const authenticate = (incoming: Parameters<typeof authenticateRequest>[0]) => authenticateRequest(incoming, {
        resolveSession: async (token: string) => ({ did: did(token) }),
        resolveRole: async (actor: string) => actor === did('admin') ? 'admin' as const
            : actor === did('moderator') ? 'moderator' as const : 'user' as const });
    const handlers = [
        createSignupInviteHandler({ service: invitations, authenticate, publicOrigin: 'https://patchwork.example' }),
        createProviderLinkHandler(links, authenticate),
        createSupportHandler({ service: {} as never, organizations: {} as never, authenticateOptional: vi.fn(),
            moderation: new PaymentModerationService(pool), authenticate }),
    ];
    let server: Server;
    let origin: string;

    const call = async (path: string, body?: unknown, actor = 'moderator') => {
        const response = await fetch(origin + path, { method: body ? 'POST' : 'GET',
            headers: { authorization: `Bearer ${actor}`, 'content-type': 'application/json' },
            ...(body ? { body: JSON.stringify(body) } : {}) });
        return { status: response.status, body: await response.json() as Record<string, any> };
    };
    const refused = async (name: string, result: ReturnType<typeof call>) => {
        const { status, body } = await result;
        expect({ status, code: body.error?.code }, name).toEqual(refusals[name]);
    };
    const count = async (table: string) => (await pool.query(`SELECT 1 FROM ${table}`)).rowCount;
    const listLinks = (actor?: string) =>
        call(`/resource-corrections/links?resourceUri=${encodeURIComponent(listing)}`, undefined, actor);

    const clear = async () => {
        await pool.query(`TRUNCATE signup_invite_links, supporter_subscriptions, payment_audit_events CASCADE`);
        await pool.query(`DELETE FROM payment_recipients WHERE kind = 'organization'`);
        await pool.query('DELETE FROM organizations WHERE created_by_did = $1', [did('owner')]);
        await pool.query('DELETE FROM resource_corrections WHERE resource_uri = $1', [listing]);
        await pool.query('DELETE FROM indexer_directory_resource_projections WHERE uri = $1', [listing]);
        await pool.query('DELETE FROM public_resource_listings WHERE resource_uri = $1', [listing]);
        await pool.query('DELETE FROM platform_roles WHERE did = $1', [did('moderator')]);
    };
    beforeAll(async () => {
        server = createServer((incoming, response) => {
            const url = new URL(incoming.url!, 'http://localhost');
            if (!handlers.some(handler => handler(incoming, response, url))) response.writeHead(404).end();
        });
        server.listen(0, '127.0.0.1'); await once(server, 'listening');
        const listening = server.address(); if (!listening || typeof listening === 'string') throw new Error('address');
        origin = `http://127.0.0.1:${listening.port}`;
    });
    beforeEach(async () => {
        await clear();
        await pool.query(`INSERT INTO platform_roles (did, role, updated_by, updated_at) VALUES ($1, 'moderator', $1, NOW())`,
            [did('moderator')]);
        await pool.query(`INSERT INTO public_resource_listings (resource_uri, source_name, source_url, source_retrieved_at,
            source_snapshot, source_expires_at, street_address, postal_code, latitude, longitude, public_access)
            VALUES ($1, 'Fictional directory', 'https://directory.example', NOW(), '{}', NOW() + INTERVAL '30 days', '1 Fictional Way',
            '60608', 41.85, -87.67, 'Public')`, [listing]);
        await pool.query(`INSERT INTO indexer_directory_resource_projections (uri, collection, author_did_hash, name, service_area,
            category, verification_status, contact, searchable_text, open_hours, operational_status, record_created_at,
            record_updated_at, source_cursor, source_event_id, record_origin) VALUES ($1, 'app.patchwork.directory.resource',
            repeat('b', 64), 'Fictional Pantry', 'Fictional Town', 'food-bank', 'unverified', '{"url":"https://pantry.example"}',
            'fictional pantry', 'Mondays', 'unknown', NOW(), NOW(), 1, 'admin-tools-fixture', 'sourced-public')`, [listing]);
    });
    afterAll(async () => {
        await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
        await clear();
        await pool.end();
    });

    it('lets only an administrator make, list and revoke signup invitations', async () => {
        const start = Date.now();
        const add = async (hoursAgo: number, uses = 0) => {
            const made = await invitations.create(did('admin'), requests.createInvitation, new Date(start - hoursAgo * hour));
            for (let use = 0; use < uses; use++) await invitations.recordSuccessfulUse(made.invitation.inviteId);
            return made.invitation.inviteId;
        };
        await add(48);
        await invitations.revoke(did('admin'), { inviteId: await add(3, 1) });
        await add(2, 2);

        const created = await call('/admin/signup-invitations', requests.createInvitation, 'admin');
        expect(created.status).toBe(201);
        expect(scrub(created.body)).toEqual(fixture('invitation-created'));
        const listed = await call('/admin/signup-invitations', undefined, 'admin');
        expect(scrub(listed.body)).toEqual(fixture('invitations'));
        expect(JSON.stringify(listed.body)).not.toContain(new URL(created.body.url).searchParams.get('invite'));

        // The same command again makes a second invitation. There is no key that would prevent it.
        await call('/admin/signup-invitations', requests.createInvitation, 'admin');
        expect(await count('signup_invite_links')).toBe(5);

        const body = { ...requests.revokeInvitation, inviteId: created.body.invitation.inviteId };
        const revoked = await call('/admin/signup-invitations/revoke', body, 'admin');
        expect(revoked.status).toBe(200);
        expect(scrub(revoked.body)).toEqual(decided.invitationRevoked);
        expect(await call('/admin/signup-invitations/revoke', body, 'admin')).toEqual(revoked);

        await refused('invalidInvitation', call('/admin/signup-invitations', { validForHours: 721 }, 'admin'));
        await refused('invitationNotFound', call('/admin/signup-invitations/revoke', { inviteId: missing }, 'admin'));
        await refused('notAnAdmin', call('/admin/signup-invitations'));
        await refused('notAnAdmin', call('/admin/signup-invitations', requests.createInvitation));
        await refused('notAnAdmin', call('/admin/signup-invitations/revoke', body));
        expect(await count('signup_invite_links')).toBe(5);
    });

    it('makes a link for a provider, shows it once and withdraws it', async () => {
        const make = async (age: number) => {
            const made = (await call('/resource-corrections/links', requests.createLink)).body;
            await pool.query(`UPDATE resource_provider_links SET created_at = NOW() - $2 * INTERVAL '1 hour' WHERE id = $1`, [made.id, age]);
            return made as { id: string; token: string };
        };
        const answer = async (token: string, openHours?: string) => {
            const { details: seen } = await links.open({ token });
            await links.answer({ token, seen, details: { name: seen.name ?? '', openHours: openHours ?? seen.openHours ?? '',
                eligibilityNotes: '', url: seen.url ?? '', phone: '' } });
        };
        await pool.query(`UPDATE resource_provider_links SET expires_at = NOW() - INTERVAL '1 hour' WHERE id = $1`, [(await make(5)).id]);
        await call('/resource-corrections/links/revoke', { id: (await make(4)).id });
        await answer((await make(3)).token, 'Tuesdays');
        await answer((await make(2)).token);

        const created = await call('/resource-corrections/links', requests.createLink);
        expect(created.status).toBe(200);
        expect(scrub(created.body)).toEqual(fixture('provider-link-created'));
        const listed = await listLinks();
        expect(scrub(listed.body)).toEqual(fixture('provider-links'));
        expect(JSON.stringify(listed.body)).not.toContain(created.body.token);

        // The same command again makes a second link.
        await call('/resource-corrections/links', requests.createLink);
        expect(await count('resource_provider_links')).toBe(6);

        // The answer is the same for a link that is already withdrawn, and for one that never existed.
        for (const id of [created.body.id, created.body.id, missing]) {
            expect(await call('/resource-corrections/links/revoke', { ...requests.revokeLink, id })).toEqual({ status: 200, body: decided.linkRevoked });
        }
        await expect(links.open({ token: created.body.token })).rejects.toMatchObject({ code: 'LINK_UNAVAILABLE' });

        await refused('invalidLink', call('/resource-corrections/links', { ...requests.createLink, recipient: ' ab ' }));
        await refused('invalidLink', call('/resource-corrections/links', { ...requests.createLink, recipientUrl: 'ftp://pantry.example' }));
        await refused('listingNotFound', call('/resource-corrections/links', { ...requests.createLink, resourceUri: `${listing}-missing` }));
        await refused('notAReviewer', listLinks('member'));
        await refused('notAReviewer', call('/resource-corrections/links', requests.createLink, 'member'));
        await refused('notAReviewer', call('/resource-corrections/links/revoke', { id: created.body.id }, 'member'));
        await pool.query(`INSERT INTO organizations (organization_id, slug, name, description, origin, non_endorsement_label,
            created_by_did, created_at, updated_at) VALUES ($1, 'fictional-pantry', 'Fictional Pantry', '', 'visitor-created', 'Listed.', $2,
            NOW(), NOW())`, [uuid(11), did('owner')]);
        await pool.query('UPDATE public_resource_listings SET claimed_by_organization_id = $2 WHERE resource_uri = $1', [listing, uuid(11)]);
        await refused('listingClaimed', call('/resource-corrections/links', requests.createLink));
    });

    it('suspends and restores donations, and keeps the first of two suspensions', async () => {
        const add = async (id: string, name: string, status: string, charges: boolean, gifts: number) => {
            const organizationId = uuid(Number(id.slice(-12)) + 10);
            await pool.query(`INSERT INTO organizations (organization_id, slug, name, description, origin, non_endorsement_label,
                created_by_did, created_at, updated_at) VALUES ($1, $2, $3, '', 'visitor-created', 'Listed.', $4, NOW(), NOW())`,
            [organizationId, name.toLowerCase().replaceAll(' ', '-'), name, did('owner')]);
            await pool.query(`INSERT INTO payment_recipients (recipient_id, kind, organization_id, display_name, stripe_account_id,
                charges_enabled, status, created_at, updated_at) VALUES ($1, 'organization', $2, $3, $4, $5, $6, NOW(), NOW())`,
            [id, organizationId, name, `acct_1Fictional${id.slice(-4)}`, charges, status]);
            for (let gift = 0; gift < gifts; gift++) await pool.query(`INSERT INTO supporter_subscriptions (subscription_id, recipient_id,
                tier_version_id, stripe_subscription_id, status, livemode, stripe_state_at, created_at, updated_at)
                VALUES (gen_random_uuid(), $1, '00000000-0000-4000-8000-000000000101', $2, 'active', FALSE, NOW(), NOW(), NOW())`,
            [id, `sub_1Fictional${id.slice(-4)}${gift}`]);
        };
        await add(suspended, 'Fictional Pantry', 'active', true, 1);
        await add(active, 'Fictional Kitchen', 'active', true, 2);
        await add(onboarding, 'Fictional Tool Library', 'onboarding', false, 0);
        await add(closed, 'Fictional Closed Kitchen', 'closed', false, 0);
        const suspend = (body: unknown, actor?: string) => call('/moderation/payment-recipients/suspend', body, actor);
        const restore = (body: unknown, actor?: string) => call('/moderation/payment-recipients/restore', body, actor);
        await suspend({ recipientId: suspended, reason: 'A fictional report needs review.' });
        expect(scrub((await call('/moderation/payment-recipients')).body)).toEqual(fixture('payment-recipients'));

        // A second suspension changes nothing, and only the reason in the answer shows it.
        const again = await suspend({ ...requests.suspend, recipientId: suspended });
        expect(again.status).toBe(200);
        expect(scrub(again.body)).toEqual(decided.alreadySuspended);
        expect(await count('payment_audit_events')).toBe(1);

        const first = await suspend(requests.suspend);
        expect(first.status).toBe(200);
        expect(scrub(first.body)).toEqual(decided.suspended);
        const restored = await restore(requests.restore);
        expect(restored.status).toBe(200);
        expect(scrub(restored.body)).toEqual(decided.restored);
        expect(await count('payment_audit_events')).toBe(3);

        await refused('notSuspended', restore(requests.restore));
        await refused('recipientClosed', suspend({ ...requests.suspend, recipientId: closed }));
        await refused('recipientNotFound', suspend({ ...requests.suspend, recipientId: missing }));
        await refused('invalidDecision', suspend({ ...requests.suspend, reason: ' ' }));
        await refused('notAModerator', call('/moderation/payment-recipients', undefined, 'member'));
        await refused('notAModerator', suspend(requests.suspend, 'member'));
        await refused('notAModerator', restore(requests.restore, 'member'));
    });

    it('names the answers of a server without these services', () => {
        // The entry point gives them before any handler exists, so there is nothing to call here.
        const entry = readFileSync(new URL('./index.ts', import.meta.url), 'utf8');
        for (const [route, name] of [['isSignupInviteRoute', 'invitationsOff'], ['isSupportRoute', 'paymentsOff']] as const) {
            const { status, code } = refusals[name];
            expect(entry.replace(/\s+/g, ' ')).toContain(
                `if (${route}(request, requestUrl)) { writeJson(response, ${status}, { error: { code: '${code}'`);
        }
    });
});
