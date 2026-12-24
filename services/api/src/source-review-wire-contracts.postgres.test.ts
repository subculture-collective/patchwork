import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { hashRefreshValue } from './db/public-resource-refresh.js';
import { authenticateRequest } from './http/authenticated-request.js';
import { createSourceRefreshHandler } from './http/source-refresh-handler.js';
import { SourceRefreshService } from './source-refresh/source-refresh-service.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    `../../../packages/mobile-contracts/fixtures/source-review-${name}.json`, import.meta.url), 'utf8'));
const pending = fixture('pending');
const resolved = fixture('resolved');
const requests = fixture('requests');
const decided = fixture('decided');
const refusals = fixture('refusals');
const [contact, review] = pending.items;
const did = (name: string) => `did:plc:fictional${name}`;
const at = '2026-11-20T12:00:00.000Z';
const organization = '55555555-5555-4555-8555-555555555596';

describe('native source review HTTP contracts', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL, max: 3 });
    const handler = createSourceRefreshHandler(new SourceRefreshService(pool), request => authenticateRequest(request, {
        resolveSession: async token => ({ did: did(token) }),
        resolveRole: async () => 'user',
    }));
    let server: Server;
    let origin: string;

    const call = async (actor: string, path: string, body?: unknown) => {
        const response = await fetch(`${origin}/admin/source-refresh/candidates${path}`, { method: body ? 'POST' : 'GET',
            headers: { authorization: `Bearer ${actor}`, 'content-type': 'application/json' },
            ...(body ? { body: JSON.stringify(body) } : {}) });
        return { status: response.status, body: await response.json() as Record<string, any> };
    };
    const refused = async (name: string, result: ReturnType<typeof call>) => {
        const { status, body } = await result;
        expect({ status, code: body.error?.code }, name).toEqual(refusals[name]);
    };
    const apply = (actor = 'reviewer') => call(actor, '/apply-contact', requests.applied);
    const dismiss = (actor: string, edit = {}) => call(actor, '/dismiss', { ...requests.dismissed, ...edit });
    const published = async () => (await pool.query(`SELECT p.contact, p.record_updated_at, l.updated_at, l.source_snapshot,
        to_jsonb(p) - 'contact' - 'record_updated_at' AS rest FROM indexer_directory_resource_projections p
        JOIN public_resource_listings l ON l.resource_uri = p.uri WHERE p.uri = $1`, [contact.resourceUri])).rows[0];
    const cleanUp = () => pool.query(`TRUNCATE source_refresh_candidates, source_refresh_runs, resource_corrections,
        resource_service_profiles, public_resource_audit_events, public_resource_listings,
        indexer_directory_resource_projections, organizations, platform_roles RESTART IDENTITY CASCADE`);

    beforeAll(async () => {
        server = createServer((request, response) => {
            if (!handler(request, response, new URL(request.url!, 'http://localhost'))) response.writeHead(404).end();
        });
        server.listen(0, '127.0.0.1'); await once(server, 'listening');
        const address = server.address(); if (!address || typeof address === 'string') throw new Error('address');
        origin = `http://127.0.0.1:${address.port}`;
    });
    beforeEach(async () => {
        await cleanUp();
        await pool.query(`INSERT INTO platform_roles(did,role,updated_by,updated_at) VALUES($1,'moderator',$1,NOW())`, [did('reviewer')]);
        await pool.query(`INSERT INTO organizations (organization_id, slug, name, description, origin, non_endorsement_label,
            created_by_did, created_at, updated_at) VALUES ($1,'fictional-source-review','Fictional Collective','Fictional',
            'visitor-created','A public listing does not imply participation or endorsement.',$2,NOW(),NOW())`,
        [organization, did('reviewer')]);
        await pool.query(`INSERT INTO organization_memberships (organization_id, member_did, role, status, invited_by_did,
            joined_at, updated_at) VALUES ($1,$2,'member','active',$2,NOW(),NOW())`, [organization, did('reviewer')]);
        for (const { resourceUri, before, evidence } of [contact, review]) {
            await pool.query(`INSERT INTO public_resource_listings (resource_uri, source_name, source_url,
                source_retrieved_at, source_snapshot, source_expires_at, street_address, postal_code, latitude,
                longitude, public_access, updated_at) VALUES ($1,$2,$3,$9,$4,NOW() + INTERVAL '90 days',$5,$6,$7,$8,'public',$9)`,
            [resourceUri, evidence.name, evidence.url, JSON.stringify(before), before.streetAddress, before.postalCode,
                before.latitude, before.longitude, at]);
            await pool.query(`INSERT INTO indexer_directory_resource_projections (uri, collection, author_did_hash, name,
                service_area, category, verification_status, contact, searchable_text, operational_status,
                record_created_at, record_updated_at, source_cursor, source_event_id, record_origin, seed_version)
                VALUES ($1,'app.patchwork.directory.resource',repeat('a',64),$2,'Example City, IL',$3,'unverified',$4,
                lower($2),'unknown',$5,$5,0,$1,'sourced-public','fixture')`,
            [resourceUri, before.name, before.category, JSON.stringify({ url: before.website, phone: before.phone }), at]);
        }
        await pool.query('INSERT INTO resource_service_profiles(resource_uri,profile) VALUES($1,$2)', [review.resourceUri,
            { version: 1, services: [{ id: 'phone', name: review.services[0].name }] }]);
        const base = { recordUpdatedAt: at, listingUpdatedAt: at, profileRevision: null, snapshotSha256: hashRefreshValue(contact.before) };
        for (const run of [contact, resolved.items[0]]) {
            await pool.query(`INSERT INTO source_refresh_runs (run_id, source_id, raw_sha256, normalized_sha256,
                catalog_sha256, retrieved_at, evidence, preview, candidate_count)
                VALUES ($1,$2,$3,$4,repeat('c',64),$5,'{}','{}',4)`,
            [run.runId, run.sourceId, run.rawSha256, run.normalizedSha256, run.retrievedAt]);
        }
        for (const row of [...pending.items, ...resolved.items]) {
            await pool.query(`INSERT INTO source_refresh_candidates (candidate_id, run_id, resource_uri, disposition,
                changed_fields, reasons, before_value, after_value, evidence, base_revision, candidate_sha256, status,
                decision_details, created_at, updated_at) VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,repeat('e',64),$11,$12,$13,$14)`,
            [row.candidateId, row.runId, row.resourceUri, row.disposition, row.changedFields,
                row.reasons, row.before, row.after, row.evidence, row === contact ? base : null, row.status, row.decisionDetails,
                row.createdAt, row.updatedAt]);
        }
    });
    afterAll(async () => {
        await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
        await cleanUp();
        await pool.end();
    });

    it('sends reviewers the changes as the apps decode them, and nobody else', async () => {
        expect(await call('reviewer', '?status=pending&page=1')).toEqual({ status: 200, body: pending });
        expect(await call('reviewer', '?status=resolved&page=1')).toEqual({ status: 200, body: resolved });
        await refused('notReviewer', call('applicant', '?status=pending&page=1'));
    });

    it('applies the contact details and nothing else, once', async () => {
        const before = await published();
        await refused('notReviewer', apply('applicant'));
        expect(await apply()).toEqual({ status: 200, body: decided.applied });
        const after = await published();
        expect(after.contact).toEqual(decided.applied.contact);
        expect(after.record_updated_at.getTime()).toBeGreaterThan(before.record_updated_at.getTime());
        expect({ rest: after.rest, listing: after.updated_at, snapshot: after.source_snapshot })
            .toEqual({ rest: before.rest, listing: before.updated_at, snapshot: before.source_snapshot });
        await refused('notApplicable', apply());
        expect((await call('reviewer', '?status=pending&page=1')).body.items).toEqual(pending.items.slice(1));
    });

    it('refuses a contact change when the listing or the source moved on, and leaves it waiting', async () => {
        const uri = contact.resourceUri;
        const listing = (set: string) => pool.query(`UPDATE public_resource_listings SET ${set} WHERE resource_uri = '${uri}'`);
        const record = (set: string) => pool.query(`UPDATE indexer_directory_resource_projections SET ${set} WHERE uri = '${uri}'`);
        await listing(`claimed_by_organization_id = '${organization}'`);
        await refused('independent', apply());
        await listing('claimed_by_organization_id = NULL, listed = FALSE');
        await refused('ownership', apply());
        await listing('listed = TRUE, updated_at = NOW()');
        await refused('listingChanged', apply());
        await listing(`updated_at = '${at}', source_url = 'https://resources.example.test/moved'`);
        await refused('evidence', apply());
        await listing(`source_url = '${contact.evidence.url}'`);
        await record(`contact = '{"url":"https://resources.example.test/info","phone":"202-555-0111"}'`);
        await refused('contactChanged', apply());
        await record(`contact = '{"url":"https://resources.example.test/info","phone":"202-555-0100"}'`);
        const correction = await pool.query(`INSERT INTO resource_corrections(resource_uri,receipt_hash,submission_hash,category,explanation)
            VALUES($1,repeat('c',64),repeat('d',64),'contact','Fictional correction that waits') RETURNING id`, [uri]);
        await refused('correctionWaiting', apply());
        await pool.query('DELETE FROM resource_corrections WHERE id = $1', [correction.rows[0].id]);
        await pool.query(`INSERT INTO resource_service_profiles(resource_uri,profile) VALUES($1,'{"version":1,"services":[]}')`, [uri]);
        await refused('profileChanged', apply());
        await pool.query('DELETE FROM resource_service_profiles WHERE resource_uri = $1', [uri]);
        const candidate = (value: unknown) => pool.query('UPDATE source_refresh_candidates SET after_value = $2 WHERE candidate_id = $1',
            [contact.candidateId, value]);
        await candidate({ ...contact.after, phone: undefined });
        await refused('scope', apply());
        await candidate(contact.after);
        expect((await call('reviewer', '?status=pending&page=1')).body).toEqual(pending);
        await pool.query('DELETE FROM public_resource_listings WHERE resource_uri = $1', [uri]);
        await refused('listingMissing', apply());
    });

    it('dismisses one change as it was seen, with a reason', async () => {
        await refused('notReviewer', dismiss('applicant'));
        await refused('missing', dismiss('reviewer', { candidateId: randomUUID() }));
        await refused('invalid', dismiss('reviewer', { reason: 'Too short' }));
        await refused('changed', dismiss('reviewer', { expectedUpdatedAt: at }));
        expect(await dismiss('reviewer')).toEqual({ status: 200, body: decided.dismissed });
        await refused('changed', dismiss('reviewer'));
        expect((await call('reviewer', '?status=resolved&page=1')).body.items.at(-1)).toMatchObject({
            candidateId: review.candidateId, status: 'dismissed', decisionDetails: { reason: requests.dismissed.reason } });
        // Only a contact change can be applied.
        await refused('notApplicable', call('reviewer', '/apply-contact', { candidateId: pending.items[2].candidateId }));
    });
});
