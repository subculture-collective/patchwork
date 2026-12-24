import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { setTimeout } from 'node:timers/promises';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { authenticateRequest } from './http/authenticated-request.js';
import { createIdempotentMutation } from './http/idempotent-mutation.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { createVerificationHandler } from './http/verification-handler.js';
import { VerificationCaseService } from './verification-case-service.js';

const fixture = (name: string) => JSON.parse(readFileSync(
    new URL(`../../../packages/mobile-contracts/fixtures/${name}.json`, import.meta.url), 'utf8'));
const did = (name: string) => `did:plc:fictional${name}`;
const organizationId = '33333333-3333-4333-8333-333333333333';
const listing = (name: string) => `at://${did('steward')}/app.patchwork.directory.resource/fictional-${name}`;
const cleanFile = '00000008-1111-4111-8111-111111111111';
const waitingFile = '00000003-1111-4111-8111-111111111111';
const evidence = { kind: 'identity', label: 'Fictional membership card', issuer: null, issuedAt: null, attachmentId: null,
    privateNotes: null };

/** Fixed times and IDs, so a response can be compared with a fixture. A new ID keeps its number within a body. */
const scrub = (body: unknown): unknown => {
    const ids: string[] = [organizationId, cleanFile];
    return JSON.parse(JSON.stringify(body), (key, value) => {
        if (/expiresAt$/i.test(key) && typeof value === 'string') return '2027-12-01T12:00:00.000Z';
        if (/At$/.test(key) && typeof value === 'string') return '2026-12-01T12:00:00.000Z';
        if (typeof value !== 'string' || !/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value)) return value;
        if (!ids.includes(value)) ids.push(value);
        const index = ids.indexOf(value);
        return index < 2 ? value : `00000000-0000-4000-8000-${String(index - 1).padStart(12, '0')}`;
    });
};

describe('native verification HTTP contracts', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL, max: 5 });
    const service = new VerificationCaseService(pool);
    // Each token names the fictional account it signs in.
    const handler = createVerificationHandler({ service,
        authenticate: incoming => authenticateRequest(incoming, {
            resolveSession: async (token: string) => ({ did: did(token) }), resolveRole: async () => 'user' as const }),
        executeIdempotent: createIdempotentMutation(new PostgresIdempotencyExecutor(pool)) });
    let server: Server;
    let origin: string;

    const call = async (actor: string, path: string, body?: unknown, key: string = randomUUID()) => {
        // The lists are in order of time, to the millisecond.
        await setTimeout(3);
        const response = await fetch(`${origin}/verification/${path}`, { method: body ? 'POST' : 'GET', headers: {
            authorization: `Bearer ${actor}`, 'content-type': 'application/json', 'idempotency-key': key },
        ...(body ? { body: JSON.stringify(body) } : {}) });
        return { status: response.status, body: await response.json() as Record<string, any> };
    };
    const refused = async (name: string, result: ReturnType<typeof call>) => {
        const { status, body } = await result;
        expect({ status, code: body.error?.code }, name).toEqual(fixture('verification-refusals')[name]);
    };
    const apply = (actor: string, change: Record<string, unknown> = {}, key?: string) =>
        call(actor, 'applications', { subjectType: 'volunteer', evidence: [evidence], ...change }, key);
    const applied = async (...input: Parameters<typeof apply>) => (await apply(...input)).body.application.id as string;
    const decide = (applicationId: string, action: string, now?: Date) =>
        service.decide(did('moderator'), { applicationId, action, reason: 'Fictional private reason.' }, now);
    const address = (actor: string, change: Record<string, unknown> = {}) => call(actor, 'exact-address/requests', {
        organizationId, resourceUri: listing('pantry'), streetAddress: '1 Fictional Way', latitude: 41.5, longitude: -87.5,
        confidentialFacility: false, ...change });
    const appeal = (actor: string, applicationId: string, reason = 'The fictional record is now complete.') =>
        call(actor, 'appeals', { applicationId, reason });

    beforeAll(async () => {
        server = createServer((incoming, response) => {
            if (!handler(incoming, response, new URL(incoming.url!, 'http://localhost'))) response.writeHead(404).end();
        });
        server.listen(0, '127.0.0.1'); await once(server, 'listening');
        const listening = server.address(); if (!listening || typeof listening === 'string') throw new Error('address');
        origin = `http://127.0.0.1:${listening.port}`;
    });
    const clear = () => pool.query(`TRUNCATE verification_audit_events, exact_public_address_requests, verification_appeals,
        verification_decisions, verification_evidence_metadata, verification_applications, private_attachments,
        organization_resource_stewardships, organization_memberships, organizations, http_idempotency_commands
        RESTART IDENTITY CASCADE`);
    beforeEach(async () => {
        await clear();
        await pool.query(`INSERT INTO organizations (organization_id, slug, name, description, origin, non_endorsement_label,
            created_by_did, created_at, updated_at) VALUES ($1, 'fictional-tool-library', 'Fictional Tool Library', '',
            'visitor-created', 'Listed for public information. Patchwork does not endorse this organization.', $2, NOW(), NOW())`,
        [organizationId, did('owner')]);
        await pool.query(`INSERT INTO organization_memberships (organization_id, member_did, role, status, invited_by_did, joined_at,
            updated_at) SELECT $1, 'did:plc:fictional' || role, role, 'active', $2, NOW(), NOW()
            FROM unnest(ARRAY['owner', 'steward', 'member']) AS role`, [organizationId, did('owner')]);
        await pool.query(`INSERT INTO organization_resource_stewardships (stewardship_id, organization_id, resource_uri, steward_did,
            status, last_reconfirmed_at, reconfirm_due_at, created_at, updated_at) SELECT gen_random_uuid(), $1, uri, $2, 'active',
            NOW(), NOW() + INTERVAL '90 days', NOW(), NOW() FROM unnest($3::text[]) AS uri`,
        [organizationId, did('steward'), [listing('pantry'), listing('shelter')]]);
        await pool.query(`INSERT INTO private_attachments (attachment_id, owner_did, purpose, filename, object_key, declared_mime,
            detected_mime, byte_size, status, upload_expires_at, retention_expires_at, created_at, updated_at)
            SELECT id::uuid, $1, 'verification-evidence', 'fictional.pdf', 'private/' || id, 'application/pdf', 'application/pdf',
            100, state, NOW(), NOW() + INTERVAL '1 year', NOW(), NOW()
            FROM (VALUES ($2::text, 'clean'), ($3::text, 'uploaded')) AS files (id, state)`,
        [did('steward'), cleanFile, waitingFile]);
    });
    afterAll(async () => {
        await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
        await clear();
        await pool.end();
    });

    it('lists the member’s own applications, appeals and address requests', async () => {
        const volunteer = await applied('steward');
        await decide(volunteer, 'deny');
        await appeal('steward', volunteer);
        const { rows: [row] } = await pool.query('SELECT appeal_id FROM verification_appeals');
        await service.decideAppeal(did('moderator'), { appealId: row.appeal_id, decision: 'denied',
            resolutionNote: 'The fictional card is still missing.' });
        const pantry = await applied('steward', { subjectType: 'resource', organizationId, resourceUri: listing('pantry'),
            evidence: [{ ...evidence, kind: 'service-authorization', issuer: 'Fictional Tool Library', attachmentId: cleanFile,
                privateNotes: 'Fictional note for the reviewer.' }] });
        await decide(pantry, 'approve');
        await applied('steward');
        const requested = await address('steward');
        await service.decideExactAddress(did('moderator'), { requestId: requested.body.request.id, decision: 'reject',
            reason: 'The fictional sign shows another number.' });
        await address('steward', { resourceUri: listing('shelter'), confidentialFacility: true });
        // Someone else's are not in the answer.
        await applied('owner', { subjectType: 'organization', organizationId });

        const mine = await call('steward', 'mine');
        expect(mine.status).toBe(200);
        expect(scrub(mine.body)).toEqual(fixture('verification-mine'));
        // The reason for a decision about an application is not sent to the applicant.
        expect(JSON.stringify(mine.body)).not.toContain('Fictional private reason.');
    });

    it('takes each form once, even when the first answer was lost', async () => {
        const key = randomUUID();
        const sent = await apply('steward', {}, key);
        expect(sent.status).toBe(201);
        expect(scrub(sent.body)).toEqual(fixture('verification-application-submitted'));
        expect(await apply('steward', {}, key)).toEqual(sent);
        await refused('applicationOpen', apply('steward'));

        await refused('appealNotAvailable', appeal('steward', sent.body.application.id));
        await decide(sent.body.application.id, 'deny');
        const appealed = await appeal('steward', sent.body.application.id);
        expect(appealed.status).toBe(201);
        expect(scrub(appealed.body)).toEqual(fixture('verification-appeal-submitted'));
        await refused('appealOpen', appeal('steward', sent.body.application.id));

        const open = await address('steward');
        expect(open.status).toBe(201);
        expect(open.body.request.status).toBe('pending');
        expect(Object.keys(open.body.request)).not.toContain('streetAddress');
        await refused('addressOpen', address('steward'));
        const confidential = await address('steward', { resourceUri: listing('shelter'), confidentialFacility: true });
        expect(scrub(confidential.body)).toEqual(fixture('verification-address-requested'));
    });

    it('renews with a new application while the approval still stands', async () => {
        const first = await applied('steward');
        await decide(first, 'approve');
        expect((await apply('steward')).status).toBe(201);
        // An approval whose year is over is listed as expired.
        await decide(await applied('member'), 'approve', new Date('2020-01-01T00:00:00Z'));
        expect((await call('member', 'mine')).body.applications[0].status).toBe('expired');
        expect((await apply('member')).status).toBe(201);
    });

    it('says why it refuses', async () => {
        const organization = { subjectType: 'organization', organizationId };
        await refused('subjectForbidden', apply('member', organization));
        await refused('subjectForbidden', apply('steward', organization));
        await refused('stewardshipRequired', apply('steward', { subjectType: 'resource', organizationId, resourceUri: listing('unassigned') }));
        await refused('fileNotReady', apply('steward', { evidence: [{ ...evidence, attachmentId: waitingFile }] }));
        await refused('fileNotReady', apply('owner', { evidence: [{ ...evidence, attachmentId: cleanFile }] }));
        await refused('invalidApplication', apply('steward', { evidence: [{ ...evidence, label: 'x'.repeat(161) }] }));
        await refused('invalidAppeal', appeal('steward', randomUUID(), 'x'.repeat(2001)));
        await refused('applicationNotFound', appeal('steward', randomUUID()));
        await refused('invalidAddress', address('steward', { latitude: 91 }));
        const denied = await applied('steward');
        await decide(denied, 'deny');
        await refused('appealForbidden', appeal('member', denied));
        await refused('subjectForbidden', address('member'));
        await refused('stewardshipRequired', address('steward', { resourceUri: listing('unassigned') }));
    });
});
