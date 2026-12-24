import { createHash, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { authenticateRequest } from './http/authenticated-request.js';
import { createIdempotentMutation } from './http/idempotent-mutation.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { createOrganizationHandler } from './http/organization-handler.js';
import { OrganizationService } from './organization-service.js';
import { PostgresProjectionQueryService } from './query-service.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    `../../../packages/mobile-contracts/fixtures/${name}.json`, import.meta.url), 'utf8'));
const refusals = fixture('stewardship-refusals');
const members = fixture('organization-members').members;
const library = fixture('organization-created').organization;
const claims = fixture('resource-claim-list').claims;
const stewardships = fixture('stewardship-list').stewardships;
const resources = fixture('stewardship-resources').resources;
const edit = fixture('listing-edit-request');
const editRefusals = fixture('listing-edit-refusals');
const listing = fixture('listing-detail').results[0];
const did = (name: string) => `did:plc:fictional${name}`;
const time = library.createdAt;
const catalog = 'at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/';
const unclaimed = `${catalog}fictional-food-shelf`;
const evidence = 'Fictional staff page naming the applicant.';

describe('native claim and stewardship HTTP contracts', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL, max: 3 });
    const authenticate = (request: Parameters<typeof authenticateRequest>[0]) => authenticateRequest(request, {
        resolveSession: async token => ({ did: did(token) }),
        resolveRole: async () => 'user',
    });
    const organizations = createOrganizationHandler({ service: new OrganizationService(pool), authenticate,
        executeIdempotent: createIdempotentMutation(new PostgresIdempotencyExecutor(pool)) });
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
    const read = (actor: string, path: string) => call(actor, `${path}?organizationId=${library.id}`);
    const claim = (actor: string, resourceUri = unclaimed, key?: string) => call(actor,
        '/organizations/resource-claims', 'POST', { resourceUri, organizationId: library.id, evidence }, key);
    const reconfirm = (actor: string, stewardshipId: string, key?: string) => call(actor,
        '/organizations/stewardships/reconfirm', 'POST', { organizationId: library.id, stewardshipId }, key);
    const assign = (actor: string, resourceUri: string, steward: string) => call(actor,
        '/organizations/stewardships', 'POST', { organizationId: library.id, resourceUri, stewardDid: did(steward) });
    const cleanUp = async () => {
        await pool.query(`TRUNCATE public_resource_claims, public_resource_audit_events, public_resource_listings,
            organizations, http_idempotency_commands RESTART IDENTITY CASCADE`);
        await pool.query(`DELETE FROM indexer_directory_resource_projections WHERE uri = ANY($1::text[])`,
            [[...resources.map((item: any) => item.uri), listing.uri]]);
        await pool.query('DELETE FROM resource_service_profiles WHERE resource_uri = $1', [listing.uri]);
    };

    beforeAll(async () => {
        server = createServer((request, response) => {
            if (!organizations(request, response, new URL(request.url!, 'http://localhost'))) response.writeHead(404).end();
        });
        server.listen(0, '127.0.0.1'); await once(server, 'listening');
        const address = server.address(); if (!address || typeof address === 'string') throw new Error('address');
        origin = `http://127.0.0.1:${address.port}`;
    });
    beforeEach(async () => {
        await cleanUp();
        await pool.query(`INSERT INTO organizations (organization_id, slug, name, description, origin,
            non_endorsement_label, created_by_did, created_at, updated_at) VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$8)`,
        [library.id, library.slug, library.name, library.description, library.origin, library.nonEndorsementLabel,
            did('owner'), time]);
        // A second steward, who is assigned nothing.
        for (const row of [...members, { ...members[2], memberDid: did('helper') }]) {
            await pool.query(`INSERT INTO organization_memberships (organization_id, member_did, role, status,
                invited_by_did, joined_at, updated_at) VALUES ($1,$2,$3,'active',$4,$5,$5)`,
            [row.organizationId, row.memberDid, row.role, row.invitedByDid, time]);
        }
        for (const uri of [...claims.map((item: any) => item.resource_uri), unclaimed]) {
            await pool.query(`INSERT INTO public_resource_listings (resource_uri, source_name, source_url,
                source_retrieved_at, source_snapshot, source_expires_at, street_address, postal_code, latitude,
                longitude, public_access) VALUES ($1,'Fictional source','https://resources.example.test/source',
                $2,'{}',$2::timestamptz + interval '90 days','100 Example Street','60000',41,-87,'public')`,
            [uri, time]);
        }
        for (const row of claims) {
            await pool.query(`INSERT INTO public_resource_claims (claim_id, resource_uri, organization_id,
                applicant_did, evidence, status, submitted_at, decided_at, decided_by_did, decision_reason)
                VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10)`,
            [row.claim_id, row.resource_uri, row.organization_id, row.applicant_did, row.evidence, row.status,
                row.submitted_at, row.decided_at, row.decided_by_did, row.decision_reason]);
            if (row.status === 'approved') await pool.query(`UPDATE public_resource_listings
                SET claimed_by_organization_id = $2 WHERE resource_uri = $1`, [row.resource_uri, row.organization_id]);
        }
        for (const item of resources) {
            await pool.query(`INSERT INTO indexer_directory_resource_projections (uri, collection, cid, revision,
                author_did_hash, name, service_area, category, verification_status, contact, searchable_text,
                operational_status, record_created_at, record_updated_at, source_cursor, source_event_id)
                VALUES ($1,'app.patchwork.directory.resource','bafy','1',$2,$3,'Fictional area',$4,'unverified',
                '{"url":"https://resources.example.test"}',$3,'open',$5,$5,1,$1)`,
            [item.uri, createHash('sha256').update(item.authorDid).digest('hex'), item.name, item.category, time]);
        }
        for (const row of stewardships) {
            await pool.query(`INSERT INTO organization_resource_stewardships (stewardship_id, organization_id,
                resource_uri, steward_did, status, last_reconfirmed_at, reconfirm_due_at, created_at, updated_at)
                VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9)`,
            [row.id, row.organizationId, row.resourceUri, row.stewardDid, row.status, row.lastReconfirmedAt,
                row.reconfirmDueAt, row.createdAt, row.updatedAt]);
        }
    });
    afterAll(async () => {
        await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
        await cleanUp();
        await pool.end();
    });

    it('reads claims, stewardships and assignable listings as the apps decode them', async () => {
        expect(await call('owner', '/organizations/resource-claims'))
            .toEqual({ status: 200, body: fixture('resource-claim-list') });
        // Another member of the same organization is not shown the applicant's claims or evidence.
        expect((await call('admin', '/organizations/resource-claims')).body).toEqual({ claims: [], reviewer: false });
        expect(await read('member', '/organizations/stewardships'))
            .toEqual({ status: 200, body: fixture('stewardship-list') });
        expect(await read('steward', '/organizations/resources'))
            .toEqual({ status: 200, body: fixture('stewardship-resources') });
        await refused('resourcesByMember', read('member', '/organizations/resources'));
        await refused('outsider', read('outsider', '/organizations/stewardships'));
    });

    it('lets only an owner or admin claim, once, a public listing nobody holds', async () => {
        await refused('claimByMember', claim('member'));
        await refused('claimBySteward', claim('steward'));
        await refused('claimNotPublic', claim('owner', `${catalog}fictional-unlisted`));
        await refused('claimTaken', claim('owner', `${catalog}fictional-clinic`));
        const key = randomUUID();
        const sent = await claim('admin', unclaimed, key);
        expect(sent).toEqual({ status: 200, body: { ...fixture('resource-claim-submitted'), claimId: expect.any(String) } });
        expect(await claim('admin', unclaimed, key)).toEqual(sent);
        await refused('claimPending', claim('owner'));
    });

    it('lets the assigned steward, an owner or an admin reconfirm, once for each key', async () => {
        const pantry = stewardships[2].id;
        await refused('reconfirmByMember', reconfirm('member', pantry));
        await refused('reconfirmByOtherSteward', reconfirm('helper', pantry));
        const key = randomUUID();
        const first = await reconfirm('steward', pantry, key);
        const saved = fixture('stewardship-saved').stewardship;
        expect(first).toEqual({ status: 200, body: { stewardship: { ...saved, lastReconfirmedAt: expect.any(String),
            reconfirmDueAt: expect.any(String), updatedAt: expect.any(String) } } });
        expect(await reconfirm('steward', pantry, key)).toEqual(first);
        expect((await pool.query(`SELECT 1 FROM organization_audit_events WHERE action = 'resource-reconfirmed'`))
            .rowCount).toBe(1);
        // A lapsed stewardship can be reconfirmed; a revoked one cannot.
        expect((await reconfirm('admin', stewardships[1].id)).body.stewardship.status).toBe('active');
        await pool.query(`UPDATE organization_resource_stewardships SET status = 'revoked' WHERE stewardship_id = $1`, [pantry]);
        await refused('reconfirmRevoked', reconfirm('owner', pantry));
    });

    it('lets only an owner or admin assign a member’s listing to someone who may look after it', async () => {
        const shelf = resources[3].uri;
        await refused('assignBySteward', assign('steward', shelf, 'steward'));
        await refused('assignToMember', assign('owner', shelf, 'member'));
        await refused('assignOutsidersListing',
            assign('owner', `at://${did('outsider')}/app.patchwork.directory.resource/x`, 'steward'));
        const assigned = await assign('admin', shelf, 'steward');
        expect(assigned.status).toBe(200);
        expect(Object.keys(assigned.body.stewardship)).toEqual(Object.keys(fixture('stewardship-saved').stewardship));
    });

    it('lets only an owner or admin of the verified holding organization edit a listing', async () => {
        const refusedEdit = async (name: string, actor: string, body: unknown = edit) => {
            const { status, body: answer } = await call(actor, '/organizations/public-resource', 'PUT', body);
            expect({ status, code: answer.error?.code }, name).toEqual(editRefusals[name]);
        };
        const published = async () => (await new PostgresProjectionQueryService(pool).queryResource(
            new URLSearchParams({ uri: listing.uri }))).body as any;
        await pool.query(`INSERT INTO indexer_directory_resource_projections (uri, collection, cid, revision,
            author_did_hash, name, service_area, category, verification_status, contact, open_hours,
            eligibility_notes, searchable_text, operational_status, record_created_at, record_updated_at,
            record_origin, source_cursor, source_event_id)
            VALUES ($1,'app.patchwork.directory.resource','bafy','1',$2,$3,$4,$5,'unverified',$6,$7,$8,$3,'unknown',
            $9,$9,'sourced-public',1,$1)`,
        [listing.uri, createHash('sha256').update(listing.authorDid).digest('hex'), listing.name, listing.serviceArea,
            listing.category, JSON.stringify(listing.contact), listing.openHours, listing.eligibilityNotes,
            listing.updatedAt]);
        const services = { version: 1, services: [] };
        await pool.query('INSERT INTO resource_service_profiles(resource_uri, profile) VALUES ($1,$2)',
            [listing.uri, JSON.stringify(services)]);

        await refusedEdit('editNotClaimed', 'owner');
        await pool.query(`UPDATE public_resource_listings SET claimed_by_organization_id = $2 WHERE resource_uri = $1`,
            [listing.uri, library.id]);
        await refusedEdit('editByMember', 'member');
        await refusedEdit('editBySteward', 'steward');
        await refusedEdit('editByOutsider', 'outsider');
        await refusedEdit('editUnverified', 'owner');
        await pool.query(`INSERT INTO verification_applications (application_id, applicant_did, subject_type,
            organization_id, subject_ref, status, submitted_at, expires_at, updated_at)
            VALUES ($1,$2,'organization',$3::uuid,$3::uuid::text,'approved',NOW(),NOW()+INTERVAL '1 year',NOW())`,
        [randomUUID(), did('owner'), library.id]);
        expect((await published()).results[0].updatedAt).toBe(edit.expectedUpdatedAt);

        const key = randomUUID();
        const saved = await call('admin', '/organizations/public-resource', 'PUT', edit, key);
        expect(saved).toEqual({ status: 200, body: fixture('listing-edit-saved') });
        expect(await call('admin', '/organizations/public-resource', 'PUT', edit, key)).toEqual(saved);
        const after = (await published()).results[0];
        expect(after).toMatchObject({ name: edit.name, openHours: edit.openHours,
            eligibilityNotes: edit.eligibilityNotes, contact: edit.contact, serviceProfile: services,
            serviceProfileRevision: 1 });
        expect(after.updatedAt).not.toBe(edit.expectedUpdatedAt);

        // The version the form was opened from is now old.
        await refusedEdit('editChanged', 'owner');
        await pool.query('DELETE FROM indexer_directory_resource_projections WHERE uri = $1', [listing.uri]);
        await refusedEdit('editGone', 'owner');
    });

    it('saves the service details an app edits, and refuses stale or unknown ones', async () => {
        const full = fixture('listing-detail-full-services').results[0];
        const request = fixture('listing-edit-services-request');
        const put = (body: unknown, key?: string) => call('owner', '/organizations/public-resource', 'PUT', body, key);
        const refusedEdit = async (name: string, body: unknown) => {
            const { status, body: answer } = await put(body);
            expect({ status, code: answer.error?.code }, name).toEqual(editRefusals[name]);
        };
        const published = async () => ((await new PostgresProjectionQueryService(pool).queryResource(
            new URLSearchParams({ uri: listing.uri }))).body as any).results[0];
        await pool.query(`INSERT INTO indexer_directory_resource_projections (uri, collection, cid, revision,
            author_did_hash, name, service_area, category, verification_status, contact, open_hours,
            eligibility_notes, searchable_text, operational_status, record_created_at, record_updated_at,
            record_origin, source_cursor, source_event_id)
            VALUES ($1,'app.patchwork.directory.resource','bafy','1',$2,$3,$4,$5,'unverified',$6,$7,$8,$3,'unknown',
            $9,$9,'sourced-public',1,$1)`,
        [full.uri, createHash('sha256').update(full.authorDid).digest('hex'), full.name, full.serviceArea,
            full.category, JSON.stringify(full.contact), full.openHours, full.eligibilityNotes, full.updatedAt]);
        await pool.query('INSERT INTO resource_service_profiles(resource_uri, revision, profile) VALUES ($1,$2,$3)',
            [full.uri, full.serviceProfileRevision, JSON.stringify(full.serviceProfile)]);
        await pool.query(`UPDATE public_resource_listings SET claimed_by_organization_id = $2 WHERE resource_uri = $1`,
            [full.uri, library.id]);
        await pool.query(`INSERT INTO verification_applications (application_id, applicant_did, subject_type,
            organization_id, subject_ref, status, submitted_at, expires_at, updated_at)
            VALUES ($1,$2,'organization',$3::uuid,$3::uuid::text,'approved',NOW(),NOW()+INTERVAL '1 year',NOW())`,
        [randomUUID(), did('owner'), library.id]);
        // What the app reads is what it was built from.
        expect((await published()).serviceProfile).toEqual(full.serviceProfile);

        await refusedEdit('editServicesChanged', { ...request, serviceProfileRevision: 2 });
        await refusedEdit('editBadReconfirmation', { ...request, reconfirmServiceIds: ['fictional-removed'] });
        expect((await published()).serviceProfile).toEqual(full.serviceProfile);

        const before = Date.now();
        expect(await put(request)).toEqual({ status: 200, body: fixture('listing-edit-saved') });
        const after = await published();
        expect(after.serviceProfileRevision).toBe(full.serviceProfileRevision + 1);
        const saved: string = after.serviceProfile.services[0].cost.evidence.confirmedAt;
        expect(Date.parse(saved)).toBeGreaterThanOrEqual(before);
        const expires = new Date(Date.parse(saved) + 30 * 86_400_000).toISOString();
        expect(after.serviceProfile).toEqual(JSON.parse(JSON.stringify(fixture('listing-edit-services-published'))
            .replaceAll('"NOW+30d"', `"${expires}"`).replaceAll('"NOW"', `"${saved}"`)));

        // The same form again: the listing has moved on.
        await refusedEdit('editServicesListingChanged', request);
    });
});
