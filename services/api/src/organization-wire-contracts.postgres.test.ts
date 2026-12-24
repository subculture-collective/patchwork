import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { authenticateRequest } from './http/authenticated-request.js';
import { createIdentityHandler } from './http/identity-handler.js';
import { createIdempotentMutation } from './http/idempotent-mutation.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { createOrganizationHandler } from './http/organization-handler.js';
import { OrganizationService } from './organization-service.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    `../../../packages/mobile-contracts/fixtures/${name}.json`, import.meta.url), 'utf8'));
const refusals = fixture('organization-refusals');
const members = fixture('organization-members').members;
const mine = fixture('organization-mine').organizations;
const library = fixture('organization-created').organization;
const did = (name: string) => `did:plc:fictional${name}`;
const time = library.createdAt;

describe('native organization HTTP contracts', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL, max: 3 });
    const service = new OrganizationService(pool);
    // Each token names the fictional account it signs in.
    const authenticate = (request: Parameters<typeof authenticateRequest>[0]) => authenticateRequest(request, {
        resolveSession: async token => ({ did: did(token) }),
        resolveRole: async () => 'user',
    });
    const organizations = createOrganizationHandler({ service, authenticate,
        executeIdempotent: createIdempotentMutation(new PostgresIdempotencyExecutor(pool)) });
    const identity = createIdentityHandler({ authenticate,
        resolve: async () => fixture('identity-resolve').identity,
        lookupHandles: async () => fixture('identity-handles').handles });
    let server: Server;
    let origin: string;

    const call = async (actor: string, path: string, method = 'GET', body?: unknown, key: string = randomUUID()) => {
        const response = await fetch(origin + path, { method, headers: { authorization: `Bearer ${actor}`,
            'content-type': 'application/json', 'idempotency-key': key },
        ...(body ? { body: JSON.stringify(body) } : {}) });
        return { status: response.status, body: await response.json() as Record<string, any> };
    };
    const refused = async (name: string, result: ReturnType<typeof call>) => {
        const { status, body } = await result;
        expect({ status, code: body.error?.code }, name).toEqual(refusals[name]);
    };
    const invite = async (invitee: string, role = 'steward', actor = 'owner') => (await call(actor,
        '/organizations/invitations', 'POST', { organizationId: library.id, inviteeDid: did(invitee), role })).body;
    const accept = (actor: string, token: string) =>
        call(actor, '/organization-invitations/accept', 'POST', { token });
    const role = (actor: string, member: string, next: string) => call(actor, '/organizations/members/role', 'PUT',
        { organizationId: library.id, memberDid: did(member), role: next });
    const remove = (actor: string, member: string, key?: string) => call(actor, '/organizations/members', 'DELETE',
        { organizationId: library.id, memberDid: did(member) }, key);

    beforeAll(async () => {
        server = createServer((request, response) => {
            const url = new URL(request.url!, 'http://localhost');
            if (!organizations(request, response, url) && !identity(request, response, url)) response.writeHead(404).end();
        });
        server.listen(0, '127.0.0.1'); await once(server, 'listening');
        const address = server.address(); if (!address || typeof address === 'string') throw new Error('address');
        origin = `http://127.0.0.1:${address.port}`;
    });
    beforeEach(async () => {
        await pool.query('TRUNCATE organizations, http_idempotency_commands RESTART IDENTITY CASCADE');
        for (const row of mine) {
            await pool.query(`INSERT INTO organizations (organization_id, slug, name, description, origin, source_url,
                source_retrieved_at, source_last_verified_at, non_endorsement_label, created_by_did, created_at, updated_at)
                VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$11)`,
            [row.id, row.slug, row.name, row.description, row.origin, row.provenance?.sourceUrl ?? null,
                row.provenance?.retrievedAt ?? null, row.provenance?.lastVerifiedAt ?? null, row.nonEndorsementLabel,
                did('owner'), time]);
        }
        for (const row of [...members, ...mine.map((item: any) => item.membership)
            .filter((item: any) => item.organizationId !== library.id)]) {
            await pool.query(`INSERT INTO organization_memberships (organization_id, member_did, role, status,
                invited_by_did, joined_at, updated_at) VALUES ($1,$2,$3,'active',$4,$5,$5)`,
            [row.organizationId, row.memberDid, row.role, row.invitedByDid, time]);
        }
    });
    afterAll(async () => {
        await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
        await pool.query('TRUNCATE organizations, http_idempotency_commands RESTART IDENTITY CASCADE');
        await pool.end();
    });

    it('reads memberships, members and accounts as the apps decode them', async () => {
        expect(await call('owner', '/organizations/mine')).toEqual({ status: 200, body: fixture('organization-mine') });
        expect(await call('owner', `/organizations/members?organizationId=${library.id}`))
            .toEqual({ status: 200, body: fixture('organization-members') });
        expect((await call('owner', '/identity/resolve?q=invitee.example.test')).body).toEqual(fixture('identity-resolve'));
        expect((await call('owner', `/identity/handles?dids=${did('admin')}`)).body).toEqual(fixture('identity-handles'));
        // A private and a missing organization read the same to an outsider.
        await refused('notAMember', call('outsider', `/organizations/members?organizationId=${library.id}`));
        await refused('notAMember', call('outsider', `/organizations/members?organizationId=${randomUUID()}`));
    });

    it('creates, invites and accepts with the response shapes the apps read', async () => {
        const created = await call('owner', '/organizations', 'POST',
            { name: 'Fictional New Group', description: '' });
        expect(created.status).toBe(201);
        const shape = fixture('organization-created');
        expect(Object.keys(created.body)).toEqual(Object.keys(shape));
        expect(Object.keys(created.body.organization)).toEqual(Object.keys(shape.organization));

        const invitation = await invite('invitee');
        const expected = fixture('organization-invitation');
        expect(invitation).toEqual({
            invitation: { ...expected.invitation, id: expect.any(String), createdAt: expect.any(String), expiresAt: expect.any(String) },
            token: expect.stringMatching(/^[A-Za-z0-9_-]{43}$/),
        });
        const accepted = await accept('invitee', invitation.token);
        const joined = fixture('organization-invitation-accepted');
        expect(accepted).toEqual({ status: 200, body: { ...joined,
            membership: { ...joined.membership, joinedAt: expect.any(String), updatedAt: expect.any(String) } } });
    });

    it('refuses wrong, expired, used and short invitation tokens', async () => {
        const { token, invitation } = await invite('invitee');
        await refused('wrongInvitation', accept('invitee', 'x'.repeat(43)));
        await refused('wrongInvitation', accept('outsider', token));
        await refused('shortInvitation', accept('invitee', 'short'));
        await pool.query(`UPDATE organization_invitations SET expires_at = now() - interval '1 day' WHERE invitation_id = $1`,
            [invitation.id]);
        await refused('expiredInvitation', accept('invitee', token));
        const fresh = await invite('invitee');
        expect((await accept('invitee', fresh.token)).status).toBe(200);
        await refused('usedInvitation', accept('invitee', fresh.token));
        await refused('alreadyMember', call('owner', '/organizations/invitations', 'POST',
            { organizationId: library.id, inviteeDid: did('invitee'), role: 'member' }));
    });

    it('keeps the owner, limits admins and applies a lost role at once', async () => {
        await refused('ownerRole', role('admin', 'owner', 'member'));
        await refused('ownerRole', role('owner', 'owner', 'member'));
        await refused('removeOwner', remove('admin', 'owner'));
        await refused('adminPromotes', role('admin', 'member', 'admin'));
        expect((await role('owner', 'admin', 'member')).status).toBe(200);
        await refused('demotedInvites', call('admin', '/organizations/invitations', 'POST',
            { organizationId: library.id, inviteeDid: did('invitee'), role: 'member' }));
    });

    it('applies a removal once when the same key is sent again', async () => {
        const key = randomUUID();
        const first = await remove('owner', 'member', key);
        expect(first).toEqual({ status: 200, body: { removed: did('member') } });
        expect(await remove('owner', 'member', key)).toEqual(first);
        await refused('notAMember', remove('owner', 'member'));
        expect((await pool.query(`SELECT 1 FROM organization_audit_events WHERE action = 'member-removed'`)).rowCount).toBe(1);
    });
});
