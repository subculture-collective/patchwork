import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { setTimeout } from 'node:timers/promises';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { AttachmentService } from './attachment-service.js';
import { createAttachmentHandler } from './http/attachment-handler.js';
import { authenticateRequest } from './http/authenticated-request.js';
import { createIdempotentMutation } from './http/idempotent-mutation.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { createVerificationHandler } from './http/verification-handler.js';
import type { PrivateObjectStore } from './private-object-store.js';
import { VerificationCaseService } from './verification-case-service.js';

const fixture = (name: string) => JSON.parse(readFileSync(
    new URL(`../../../packages/mobile-contracts/fixtures/evidence-review-${name}.json`, import.meta.url), 'utf8'));
const requests = fixture('requests');
const refusals = fixture('refusals');
const did = (name: string) => `did:plc:fictional${name}`;
const organizationId = '33333333-3333-4333-8333-333333333333';
const listing = (name: string) => `at://${did('steward')}/app.patchwork.directory.resource/fictional-${name}`;
const file = (index: number) => `0000000${index}-1111-4111-8111-111111111111`;
const [cleanFile, heldFile] = [file(6), file(7)];
const day = 24 * 60 * 60 * 1_000;
const evidence = { kind: 'identity', label: 'Fictional membership card', issuer: null, issuedAt: null, attachmentId: null,
    privateNotes: null };

/** Fixed times and IDs, so a response can be compared with a fixture. A new ID keeps its number within a body. */
const scrub = (body: unknown): unknown => {
    const known = [organizationId, cleanFile, heldFile];
    const ids: string[] = [];
    return JSON.parse(JSON.stringify(body), (key, value) => {
        if (/expiresAt$/i.test(key) && typeof value === 'string') return '2027-12-01T12:00:00.000Z';
        if (/At$/.test(key) && typeof value === 'string' && value.length > 10) return '2026-12-01T12:00:00.000Z';
        if (typeof value !== 'string' || known.includes(value) || !/^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value)) return value;
        if (!ids.includes(value)) ids.push(value);
        return `00000000-0000-4000-8000-${String(ids.indexOf(value) + 1).padStart(12, '0')}`;
    });
};

describe('native evidence review HTTP contracts', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL, max: 5 });
    const service = new VerificationCaseService(pool);
    const attachments = new AttachmentService(pool, {} as PrivateObjectStore, { scan: vi.fn() }, 's'.repeat(32),
        'https://patchwork.example/api');
    // Each token names the fictional account it signs in.
    const authenticate = (incoming: Parameters<typeof authenticateRequest>[0]) => authenticateRequest(incoming, {
        resolveSession: async (token: string) => ({ did: did(token) }),
        resolveRole: async (actor: string) => actor === did('reviewer') || actor === did('second') ? 'moderator' as const : 'user' as const });
    const verification = createVerificationHandler({ service, authenticate,
        executeIdempotent: createIdempotentMutation(new PostgresIdempotencyExecutor(pool)) });
    const files = createAttachmentHandler({ service: attachments, authenticate });
    let server: Server;
    let origin: string;

    const call = async (path: string, body?: unknown, actor = 'reviewer', key: string = randomUUID()) => {
        const response = await fetch(origin + path, { method: body ? 'POST' : 'GET', headers: {
            authorization: `Bearer ${actor}`, 'content-type': 'application/json', 'idempotency-key': key },
        ...(body ? { body: JSON.stringify(body) } : {}) });
        return { status: response.status, body: await response.json() as Record<string, any> };
    };
    const refused = async (name: string, result: ReturnType<typeof call>) => {
        const { status, body } = await result;
        expect({ status, code: body.error?.code }, name).toEqual(refusals[name]);
    };
    const count = async (table: string) => (await pool.query(`SELECT 1 FROM ${table}`)).rowCount;

    const apply = async (actor: string, change: Record<string, unknown> = {}, at?: Date): Promise<string> => {
        // The lists are in order of time, to the millisecond.
        await setTimeout(3);
        const sent = await service.submitApplication(did(actor), { subjectType: 'volunteer', evidence: [evidence], ...change }, at);
        return (sent as { application: { id: string } }).application.id;
    };
    const approve = (applicationId: string, at?: Date) =>
        service.decide(did('second'), { applicationId, action: 'approve', reason: 'Fictional reason.' }, at);
    const pantry = { subjectType: 'resource', organizationId, resourceUri: listing('pantry'), evidence: [
        { ...evidence, kind: 'service-authorization', label: 'Fictional authorization letter', issuer: 'Fictional Tool Library',
            issuedAt: '2026-11-15', attachmentId: cleanFile, privateNotes: 'Fictional note for the reviewer.' }] };
    const organization = { subjectType: 'organization', organizationId };
    const verified = async () => {
        await approve(await apply('owner', organization));
        const resource = await apply('steward', pantry);
        await approve(resource);
        return resource;
    };
    const askForAddress = async (name = 'pantry', confidentialFacility = false): Promise<string> => {
        await setTimeout(3);
        const sent = await service.requestExactAddress(did('steward'), { organizationId, resourceUri: listing(name),
            streetAddress: `${name.length} Fictional Way`, latitude: 41.5, longitude: -87.5, confidentialFacility });
        return (sent as { request: { id: string } }).request.id;
    };
    const appealed = async (): Promise<string> => {
        const applicationId = await apply('member');
        await service.decide(did('second'), { applicationId, action: 'deny', reason: 'Fictional reason.' });
        const sent = await service.submitAppeal(did('member'), { applicationId, reason: 'The fictional record is now complete.' });
        return (sent as { appeal: { id: string } }).appeal.id;
    };
    /** What the reviewer sees now, as a client reads it before a decision. */
    const seen = async (id: string) => {
        const queue = (await call('/verification/review')).body;
        const addresses = (await call('/verification/exact-address/review')).body;
        return [...queue.applications, ...addresses.requests].find((item: { id: string }) => item.id === id);
    };

    beforeAll(async () => {
        server = createServer((incoming, response) => {
            const url = new URL(incoming.url!, 'http://localhost');
            if (!verification(incoming, response, url) && !files(incoming, response, url)) response.writeHead(404).end();
        });
        server.listen(0, '127.0.0.1'); await once(server, 'listening');
        const listening = server.address(); if (!listening || typeof listening === 'string') throw new Error('address');
        origin = `http://127.0.0.1:${listening.port}`;
    });
    const clear = () => pool.query(`TRUNCATE verification_audit_events, exact_public_address_requests, verification_appeals,
        verification_decisions, verification_evidence_metadata, verification_applications, attachment_moderator_actions,
        attachment_deletion_jobs, private_attachments, organization_resource_stewardships, organization_memberships, organizations,
        http_idempotency_commands RESTART IDENTITY CASCADE`);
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
        await pool.query(`INSERT INTO private_attachments (attachment_id, owner_did, purpose, filename, object_key, derivative_object_key,
            declared_mime, detected_mime, byte_size, status, upload_expires_at, retention_expires_at, created_at, updated_at)
            SELECT id::uuid, $1, 'verification-evidence', 'fictional.pdf', 'private/' || id, 'private/clean/' || id, 'application/pdf',
            'application/pdf', 100, 'clean', NOW(), NOW() + INTERVAL '1 year', NOW(), NOW() FROM unnest($2::text[]) AS id`,
        [did('steward'), [cleanFile, heldFile]]);
    });
    afterAll(async () => {
        await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
        await clear();
        await pool.end();
    });

    it('lists what waits for a reviewer, and nothing for anyone else', async () => {
        const start = Date.now();
        // It ends in ten days, which is when approvals come back into the list.
        await approve(await apply('owner', organization, new Date(start - 356 * day)), new Date(start - 355 * day));
        await apply('steward', { ...pantry, evidence: [...pantry.evidence, { ...evidence, attachmentId: heldFile }] });
        await pool.query(`UPDATE private_attachments SET status = 'quarantined' WHERE attachment_id = $1`, [heldFile]);
        // Evidence of one application has one time, so the order within it is that of random IDs.
        await pool.query(`UPDATE verification_evidence_metadata SET created_at = created_at + INTERVAL '1 millisecond'
            WHERE attachment_id = $1`, [heldFile]);
        await apply('reviewer');
        await appealed();
        const queue = await call('/verification/review');
        expect(queue.status).toBe(200);
        expect(scrub(queue.body)).toEqual(fixture('queue'));

        await askForAddress();
        await askForAddress('shelter', true);
        const addresses = await call('/verification/exact-address/review');
        expect(scrub(addresses.body)).toEqual(fixture('addresses'));

        await refused('notAReviewer', call('/verification/review', undefined, 'member'));
        await refused('notAReviewer', call('/verification/exact-address/review', undefined, 'member'));
    });

    it('records a decision about an application once, as the reviewer saw it', async () => {
        const application = await apply('member');
        const { updatedAt } = await seen(application);
        const body = { ...requests.approve, applicationId: application, expectedUpdatedAt: updatedAt };
        const key = randomUUID();
        const approved = await call('/verification/decisions', body, 'reviewer', key);
        expect(approved.status).toBe(200);
        expect(scrub(approved.body)).toEqual(fixture('decided').application);
        expect(await call('/verification/decisions', body, 'reviewer', key)).toEqual(approved);

        const saw = approved.body.application.updatedAt;
        await setTimeout(3);
        const renewed = await call('/verification/decisions', { ...requests.renew, applicationId: application, expectedUpdatedAt: saw });
        expect(renewed.status).toBe(200);
        // A second reviewer who still sees the first approval changes nothing.
        for (const late of [requests.renew, requests.revoke]) await refused('applicationChanged',
            call('/verification/decisions', { ...late, applicationId: application, expectedUpdatedAt: saw }, 'second'));
        expect(await count('verification_decisions')).toBe(2);
        await refused('decisionConflict', call('/verification/decisions', { applicationId: application, action: 'deny', reason: 'x' }));

        // The web sends no `expectedUpdatedAt`, and its decision applies to whatever is there.
        const revoked = await call('/verification/decisions', { applicationId: application, action: 'revoke', reason: 'x' });
        expect(revoked.body.application.status).toBe('revoked');
        await refused('renewalConflict', call('/verification/decisions', { applicationId: application, action: 'renew', reason: 'x' }));
        await refused('applicationNotFound', call('/verification/decisions', { ...requests.deny, expectedUpdatedAt: undefined }));
        await refused('invalidDecision', call('/verification/decisions', { ...requests.deny, reason: ' ' }));
        await refused('invalidDecision', call('/verification/decisions', { ...requests.deny, expectedUpdatedAt: 'yesterday' }));
        await refused('notAReviewer', call('/verification/decisions', requests.deny, 'member'));
    });

    it('revokes an approval with the exact address and the files that depended on it', async () => {
        const resource = await verified();
        const address = await askForAddress();
        const sent = await call('/verification/exact-address/decisions', { ...requests.approveAddress, requestId: address,
            expectedUpdatedAt: (await seen(address)).updatedAt });
        expect(sent.status).toBe(200);
        expect(scrub(sent.body)).toEqual(fixture('decided').address);
        const shown = () => pool.query('SELECT 1 FROM eligible_public_resource_addresses WHERE resource_uri = $1', [listing('pantry')]);
        expect((await shown()).rowCount).toBe(1);

        const revoked = await call('/verification/decisions', { applicationId: resource, action: 'revoke', reason: 'x' });
        expect(revoked.body.application.status).toBe('revoked');
        expect((await shown()).rowCount).toBe(0);
        await attachments.runLifecycleReconciliation();
        expect((await pool.query('SELECT 1 FROM private_attachments WHERE attachment_id = $1', [cleanFile])).rowCount).toBe(0);
        // An appeal that succeeds brings back the approval, not the address.
        const appeal = await service.submitAppeal(did('steward'), { applicationId: resource, reason: 'x' });
        await service.decideAppeal(did('second'), { appealId: (appeal as { appeal: { id: string } }).appeal.id, decision: 'upheld',
            resolutionNote: 'x' });
        expect((await shown()).rowCount).toBe(0);
    });

    it('decides an appeal once', async () => {
        const upheld = await appealed();
        const key = randomUUID();
        const body = { ...requests.uphold, appealId: upheld };
        const answer = await call('/verification/appeal-decisions', body, 'reviewer', key);
        expect(answer.status).toBe(200);
        expect(scrub(answer.body)).toEqual(fixture('decided').appeal);
        expect(await call('/verification/appeal-decisions', body, 'reviewer', key)).toEqual(answer);
        expect((await pool.query('SELECT status FROM verification_applications')).rows).toEqual([{ status: 'approved' }]);
        await refused('appealNotFound', call('/verification/appeal-decisions', { ...requests.denyAppeal, appealId: upheld }, 'second'));
        await refused('invalidAppealDecision', call('/verification/appeal-decisions', { ...requests.denyAppeal, resolutionNote: '' }));
    });

    it('does not approve an address without both verifications, or one that changed', async () => {
        const address = await askForAddress();
        const { updatedAt } = await seen(address);
        const body = { ...requests.approveAddress, requestId: address, expectedUpdatedAt: updatedAt };
        const held = await call('/verification/exact-address/decisions', body);
        expect(held.status).toBe(200);
        expect(scrub(held.body)).toEqual(fixture('decided').addressHeld);
        await refused('addressChanged', call('/verification/exact-address/decisions', { ...body, decision: 'reject' }, 'second'));

        const shelter = await askForAddress('shelter', true);
        await refused('confidential', call('/verification/exact-address/decisions', { ...requests.approveAddress, requestId: shelter,
            expectedUpdatedAt: (await seen(shelter)).updatedAt }));
        const rejected = await call('/verification/exact-address/decisions', { ...requests.rejectAddress, requestId: shelter,
            expectedUpdatedAt: (await seen(shelter)).updatedAt });
        expect(rejected.body.request.status).toBe('rejected');
        await refused('addressNotFound', call('/verification/exact-address/decisions', { ...requests.rejectAddress, expectedUpdatedAt: undefined }));
        await refused('invalidAddressDecision', call('/verification/exact-address/decisions', { ...requests.rejectAddress, reason: '' }));
    });

    it('acts on a private file only in the state the reviewer saw', async () => {
        const answers = fixture('decided').files;
        const review = (body: unknown, actor?: string) => call('/attachments/review', body, actor);
        expect(await review(requests.quarantineFile)).toEqual({ status: 200, body: answers.quarantine });
        // The same command again, because the first answer was lost, or a second reviewer.
        await refused('fileChanged', review(requests.quarantineFile));
        await refused('fileChanged', review(requests.deleteFile, 'second'));
        await refused('fileNotClean', call('/attachments/access', { attachmentId: cleanFile }));
        expect(await count('attachment_moderator_actions')).toBe(1);

        expect(await review(requests.rescanFile)).toEqual({ status: 200, body: answers.rescan });
        // The web sends no `expectedStatus`.
        expect(await review({ attachmentId: cleanFile, action: 'delete', reason: 'x' })).toEqual({ status: 200, body: answers.delete });
        await refused('fileNotFound', review(requests.deleteFile));
        await refused('invalidFileReview', review({ ...requests.deleteFile, reason: '' }));
        await refused('notAReviewer', review(requests.deleteFile, 'steward'));
        // A reviewer who does not own the file can open it.
        expect((await call('/attachments/access', { attachmentId: heldFile })).status).toBe(200);
    });
});
