import { createHash, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { resourceDirectorySchema } from '@patchwork/shared';
import { persistResourceDirectory } from './db/resource-directory-store.js';
import { authenticateRequest } from './http/authenticated-request.js';
import { createIdempotentMutation } from './http/idempotent-mutation.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { createOrganizationHandler } from './http/organization-handler.js';
import { createResourceCorrectionHandler } from './http/resource-correction-handler.js';
import { createSourceRefreshHandler } from './http/source-refresh-handler.js';
import { OrganizationService } from './organization-service.js';
import { ResourceCorrectionService } from './resource-correction-service.js';
import { SourceRefreshService } from './source-refresh/source-refresh-service.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    `../../../packages/mobile-contracts/fixtures/${name}.json`, import.meta.url), 'utf8'));
const corrections = fixture('listing-review-corrections');
const claims = fixture('listing-review-claims');
const services = fixture('listing-review-services');
const evidence = fixture('listing-review-evidence');
const requests = fixture('listing-review-requests');
const decided = fixture('listing-review-decided');
const refusals = fixture('listing-review-refusals');
const listing = fixture('listing-detail').results[0];
const did = (name: string) => `did:plc:fictional${name}`;
const [pendingClaim, ownClaim, approvedClaim] = claims.claims;
const [meals, warmline] = services.items;
const facts = evidence.items as any[];
const missing = '00000000-0000-4000-8000-000000000000';

describe('native listing review HTTP contracts', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL, max: 3 });
    const authenticate = (request: Parameters<typeof authenticateRequest>[0]) => authenticateRequest(request, {
        resolveSession: async token => ({ did: did(token) }),
        resolveRole: async () => 'user',
    });
    const handlers = [
        createResourceCorrectionHandler(new ResourceCorrectionService(pool), authenticate),
        createSourceRefreshHandler(new SourceRefreshService(pool), authenticate),
        createOrganizationHandler({ service: new OrganizationService(pool), authenticate,
            executeIdempotent: createIdempotentMutation(new PostgresIdempotencyExecutor(pool)) }),
    ];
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
    const correct = (actor: string, body: unknown) => call(actor, '/resource-corrections/review', 'POST', body);
    const decideClaim = (actor: string, body: unknown, key?: string) =>
        call(actor, '/organizations/resource-claims/decision', 'PUT', body, key);
    const readFacts = (actor: string) => call(actor, '/admin/source-refresh/directory-evidence', 'POST',
        { subjectType: 'service', subjectId: meals.id });
    const decideFact = (actor: string, body: unknown) =>
        call(actor, '/admin/source-refresh/directory-evidence/decisions', 'POST', body);
    const uris = [listing.uri, ownClaim.resource_uri, approvedClaim.resource_uri];
    const cleanUp = () => pool.query(`TRUNCATE public_resource_claims, public_resource_audit_events,
        public_resource_listings, indexer_directory_resource_projections, organizations, verification_applications,
        platform_roles, directory_organizations, directory_places, directory_services, http_idempotency_commands
        RESTART IDENTITY CASCADE`);

    beforeAll(async () => {
        server = createServer((request, response) => {
            const url = new URL(request.url!, 'http://localhost');
            if (!handlers.some(handle => handle(request, response, url))) response.writeHead(404).end();
        });
        server.listen(0, '127.0.0.1'); await once(server, 'listening');
        const address = server.address(); if (!address || typeof address === 'string') throw new Error('address');
        origin = `http://127.0.0.1:${address.port}`;
    });
    beforeEach(async () => {
        await cleanUp();
        for (const name of ['reviewer', 'otherreviewer', 'reporter', 'member']) {
            await pool.query(`INSERT INTO platform_roles(did,role,updated_by,updated_at) VALUES($1,'moderator',$1,NOW())`, [did(name)]);
        }
        for (const uri of uris) {
            await pool.query(`INSERT INTO public_resource_listings (resource_uri, source_name, source_url,
                source_retrieved_at, source_snapshot, source_expires_at, street_address, postal_code, latitude,
                longitude, public_access) VALUES ($1,'Fictional source','https://resources.example.test/source',
                NOW(),$2,NOW() + INTERVAL '90 days','100 Example Street','60000',41,-87,'public')`,
            [uri, JSON.stringify({ name: listing.name })]);
        }
        await pool.query(`INSERT INTO indexer_directory_resource_projections (uri, collection, cid, revision,
            author_did_hash, name, service_area, category, verification_status, contact, open_hours,
            eligibility_notes, searchable_text, operational_status, record_created_at, record_updated_at,
            source_cursor, source_event_id)
            VALUES ($1,'app.patchwork.directory.resource','bafy','1',$2,$3,$4,$5,'unverified',$6,$7,$8,$3,'unknown',$9,$9,1,$1)`,
        [listing.uri, createHash('sha256').update(listing.authorDid).digest('hex'), listing.name, listing.serviceArea,
            listing.category, JSON.stringify(listing.contact), listing.openHours, listing.eligibilityNotes, listing.updatedAt]);
        for (const [index, row] of [pendingClaim, ownClaim].entries()) {
            await pool.query(`INSERT INTO organizations (organization_id, slug, name, description, origin,
                non_endorsement_label, created_by_did, created_at, updated_at)
                VALUES ($1,$2,$3,'Fictional','visitor-created',
                'A public listing does not imply participation or endorsement.',$4,NOW(),NOW())`,
            [row.organization_id, `fictional-${index}`, row.organization_name, row.applicant_did]);
        }
        for (const [organization, member, role] of [[pendingClaim, 'applicant', 'owner'], [pendingClaim, 'member', 'member'],
            [ownClaim, 'colleague', 'owner'], [ownClaim, 'reviewer', 'admin']] as const) {
            await pool.query(`INSERT INTO organization_memberships (organization_id, member_did, role, status,
                invited_by_did, joined_at, updated_at) VALUES ($1,$2,$3,'active',$2,NOW(),NOW())`,
            [organization.organization_id, did(member), role]);
        }
        for (const row of claims.claims) {
            await pool.query(`INSERT INTO public_resource_claims (claim_id, resource_uri, organization_id,
                applicant_did, evidence, status, submitted_at, decided_at, decided_by_did, decision_reason)
                VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10)`,
            [row.claim_id, row.resource_uri, row.organization_id, row.applicant_did, row.evidence, row.status,
                row.submitted_at, row.decided_at, row.decided_by_did, row.decision_reason]);
            if (row.status === 'approved') await pool.query(`UPDATE public_resource_listings
                SET claimed_by_organization_id = $2 WHERE resource_uri = $1`, [row.resource_uri, row.organization_id]);
        }
        for (const row of corrections.items) {
            const receipt = createHash('sha256').update(row.id).digest('hex');
            await pool.query(`INSERT INTO resource_corrections (id, resource_uri, reporter_did, receipt_hash,
                submission_hash, category, explanation, source_url, status, revision, response, submitted_at,
                updated_at, provider_answer) VALUES ($1,$2,$3,$4,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13)`,
            [row.id, row.resource_uri, row.provider_answer ? null : did('reporter'), receipt, row.category, row.explanation,
                row.source_url, row.status, row.revision, row.response, row.submitted_at, row.updated_at,
                row.provider_answer && JSON.stringify(row.provider_answer)]);
            if (row.provider_link) await pool.query(`INSERT INTO resource_provider_links (resource_uri, token_hash,
                recipient, recipient_url) VALUES ($1,$2,$3,$4)`,
            [row.resource_uri, receipt, row.provider_link.recipient, row.provider_link.recipientUrl]);
        }
        await persistResourceDirectory(pool, resourceDirectorySchema.parse({ version: 1,
            organizations: [{ id: 'fictional-publisher', name: meals.organizationName }],
            places: [{ id: 'fictional-site', name: 'Fictional site', visibility: 'public', legacyResourceUri: listing.uri }],
            services: [{ id: meals.id, name: meals.name, organizationId: 'fictional-publisher', delivery: 'in-person' },
                { id: warmline.id, name: warmline.name, delivery: 'remote' }],
            serviceLocations: [{ id: 'fictional-meals-site', serviceId: meals.id, placeId: 'fictional-site' }],
            assertions: [...facts.map(item => item.assertion),
                { ...facts[0].assertion, id: 'fictional-warmline:appointment', subjectId: warmline.id }] }), { source: 'fictional-import' });
        for (const { assertion, review } of facts.filter(item => item.review)) {
            await pool.query(`INSERT INTO directory_assertion_reviews(assertion_id,revision,decision,review_state,
                conflict_state,reviewer_did,reason,decided_at) VALUES($1,$2,$3,$4,$5,$6,$7,$8)`,
            [assertion.id, review.revision, review.decision, review.reviewState, review.conflictState,
                review.reviewerDid, review.reason, review.decidedAt]);
        }
    });
    afterAll(async () => {
        await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
        await cleanUp();
        await pool.end();
    });

    it('sends reviewers the lists as the apps decode them, and nobody else', async () => {
        expect(await call('reviewer', '/resource-corrections/review?page=1')).toEqual({ status: 200, body: corrections });
        expect(await call('reviewer', '/organizations/resource-claims')).toEqual({ status: 200, body: claims });
        expect(await call('reviewer', '/admin/source-refresh/directory-evidence/services?status=pending'))
            .toEqual({ status: 200, body: services });
        expect(await call('reviewer', '/admin/source-refresh/directory-evidence/services?status=resolved'))
            .toEqual({ status: 200, body: { items: [], nextCursor: null } });
        expect(await readFacts('reviewer')).toEqual({ status: 200, body: { ...evidence, evaluatedAt: expect.any(String) } });
        await refused('notReviewer', call('applicant', '/resource-corrections/review?page=1'));
        await refused('notReviewer', call('applicant', '/admin/source-refresh/directory-evidence/services?status=pending'));
        await refused('notReviewer', readFacts('applicant'));
        // This route also serves applicants, so it answers with their own claims.
        expect((await call('outsider', '/organizations/resource-claims')).body).toEqual({ claims: [], reviewer: false });
    });

    it('decides a correction once, against the listing the reviewer saw', async () => {
        const { correctionApplied: applied, correctionAsked: asked, providerAnswerApplied } = requests;
        await refused('notReviewer', correct('applicant', asked));
        await refused('independent', correct('reporter', asked));
        await refused('correctionMissing', correct('reviewer', { ...asked, id: missing }));
        await refused('correctionInvalid', correct('reviewer', { ...asked, response: 'Short' }));
        await refused('correctionEvidence', correct('reviewer', { ...applied, sourceUrl: undefined }));
        await refused('listingChanged', correct('reviewer', { ...applied, expectedUpdatedAt: '2026-11-15T12:00:00.000Z' }));
        expect(await correct('reviewer', applied)).toEqual({ status: 200, body: decided.correction });
        await refused('correctionChanged', correct('reviewer', applied));
        const published = async () => (await pool.query(`SELECT contact, open_hours, record_updated_at
            FROM indexer_directory_resource_projections WHERE uri = $1`, [listing.uri])).rows[0];
        expect((await published()).contact).toEqual(applied.patch.contact);
        // A provider's own answer needs no other source.
        expect(await correct('reviewer', { ...providerAnswerApplied,
            expectedUpdatedAt: (await published()).record_updated_at.toISOString() }))
            .toEqual({ status: 200, body: decided.correction });
        expect(await published()).toMatchObject({ contact: providerAnswerApplied.patch.contact,
            open_hours: providerAnswerApplied.patch.openHours });
        expect((await call('reviewer', '/resource-corrections/review?page=1')).body.items).toHaveLength(1);
    });

    it('sends a question back and keeps the correction in the list', async () => {
        expect(await correct('reviewer', requests.correctionAsked)).toEqual({ status: 200, body: decided.correction });
        expect((await call('reviewer', '/resource-corrections/review?page=1')).body.items[0])
            .toMatchObject({ status: 'needs-information', revision: 2, response: requests.correctionAsked.response });
    });

    it('lets a reviewer outside the organization decide a claim, once for each key', async () => {
        const approve = requests.claimApproved;
        await refused('notReviewer', decideClaim('applicant', approve));
        // Any active member is refused, also one who cannot manage the organization.
        await refused('independent', decideClaim('member', approve));
        await refused('independent', decideClaim('reviewer', { ...approve, claimId: ownClaim.claim_id }));
        await refused('claimMissing', decideClaim('reviewer', { ...approve, claimId: missing }));
        await refused('claimUnverified', decideClaim('reviewer', approve));
        const role = (value: string) => pool.query(`UPDATE organization_memberships SET role = $2 WHERE member_did = $1`,
            [did('applicant'), value]);
        await role('member');
        await refused('claimApplicantLeft', decideClaim('reviewer', approve));
        await role('owner');
        await pool.query(`INSERT INTO verification_applications (application_id, applicant_did, subject_type,
            organization_id, subject_ref, status, submitted_at, decided_at, expires_at, updated_at)
            VALUES (gen_random_uuid(),$2,'organization',$1::uuid,$1::text,'approved',NOW(),NOW(),
            NOW() + INTERVAL '1 day',NOW())`, [pendingClaim.organization_id, did('applicant')]);
        const held = (organization: string | null) => pool.query(`UPDATE public_resource_listings
            SET claimed_by_organization_id = $2 WHERE resource_uri = $1`, [pendingClaim.resource_uri, organization]);
        await held(ownClaim.organization_id);
        await refused('claimTaken', decideClaim('reviewer', approve));
        await held(null);
        const key = randomUUID();
        expect(await decideClaim('reviewer', approve, key)).toEqual({ status: 200, body: decided.claim });
        expect(await decideClaim('reviewer', approve, key)).toEqual({ status: 200, body: decided.claim });
        await refused('claimDecided', decideClaim('reviewer', approve));
        expect((await decideClaim('reviewer', { ...approve, action: 'revoke' })).body.status).toBe('revoked');
    });

    it('records one decision on each revision of a fact', async () => {
        const accept = requests.factAccepted;
        await refused('notReviewer', decideFact('applicant', accept));
        await refused('factMissing', decideFact('reviewer', { ...accept, assertionId: 'fictional-missing' }));
        await refused('factNotAllowed', decideFact('reviewer', { ...accept, assertionId: `${meals.id}:documents` }));
        // An organization that claimed the listing cannot review what is said about its own service.
        const held = (organization: string | null) => pool.query(`UPDATE public_resource_listings
            SET claimed_by_organization_id = $2 WHERE resource_uri = $1`, [listing.uri, organization]);
        await held(ownClaim.organization_id);
        await refused('independent', decideFact('reviewer', accept));
        await held(null);
        expect(await decideFact('reviewer', accept)).toEqual({ status: 200, body: { ...decided.fact,
            review: { ...decided.fact.review, decidedAt: expect.any(String) } } });
        await refused('factChanged', decideFact('reviewer', accept));
    });
});
