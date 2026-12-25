import { SourceRefreshService } from '../source-refresh/source-refresh-service.js';
import { AccountPrivacyService } from '../account-privacy-service.js';
import { randomUUID } from 'node:crypto';
import { Pool } from 'pg';
import { afterAll, describe, expect, it } from 'vitest';
import { ZodError } from 'zod';
import { currentDirectoryAssertion, resourceDirectorySchema } from '@patchwork/shared';
import { persistResourceDirectory, readDirectoryAssertions } from './resource-directory-store.js';
import { backfillResourceDirectory } from './backfill-resource-directory.js';

const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL });
const prefix = `at://zzzz-directory-test/${randomUUID()}`;
const entity = (name: string) => `${prefix}/${name}`;
const evidence = { sourceId: 'publisher-one', sourceName: 'Publisher', sourceUrl: 'https://example.org/services',
    observedAt: '2026-09-20T00:00:00Z', confirmedAt: '2026-09-01T00:00:00Z', expiresAt: '2026-10-01T00:00:00Z',
    reviewState: 'reviewed', conflictState: 'none', rawSha256: 'a'.repeat(64) };
const graph = () => resourceDirectorySchema.parse({ version: 1,
    organizations: [{ id: entity('org'), name: 'Community aid' }],
    places: [{ id: entity('site-a'), name: 'Community center', visibility: 'public' },
        { id: entity('site-b'), name: 'Confidential site', visibility: 'confidential' }],
    services: [{ id: entity('food'), name: 'Meals', organizationId: entity('org'), delivery: 'in-person' },
        { id: entity('phone'), name: 'Phone advice', delivery: 'remote' },
        { id: entity('advice'), name: 'Advice', delivery: 'hybrid' }],
    serviceLocations: [{ id: entity('food-a'), serviceId: entity('food'), placeId: entity('site-a') },
        { id: entity('food-b'), serviceId: entity('food'), placeId: entity('site-b') },
        { id: entity('advice-a'), serviceId: entity('advice'), placeId: entity('site-a') }],
    assertions: [{ id: entity('cost-one'), subjectType: 'service', subjectId: entity('food'), field: 'cost', value: 'Free', evidence },
        { id: entity('cost-two'), subjectType: 'service', subjectId: entity('food'), field: 'cost', value: '$5 suggested',
            evidence: { ...evidence, sourceId: 'publisher-two', conflictState: 'open' } }],
});
const collector = { source: 'test-import' };
const claimingOrganization = randomUUID();
afterAll(async () => {
    await pool.query('DELETE FROM directory_assertion_reviews WHERE strpos(assertion_id,$1)>0', [prefix]);
    for (const table of ['directory_assertions', 'directory_service_locations', 'directory_services', 'directory_places', 'directory_organizations'])
        await pool.query(`DELETE FROM ${table} WHERE strpos(id,$1)>0`, [prefix]);
    await pool.query('DELETE FROM resource_service_profiles WHERE strpos(resource_uri,$1)>0', [prefix]);
    await pool.query('DELETE FROM resource_service_profile_history WHERE strpos(resource_uri,$1)>0', [prefix]);
    await pool.query('DELETE FROM public_resource_listings WHERE strpos(resource_uri,$1)>0', [prefix]);
    await pool.query('DELETE FROM organizations WHERE organization_id=$1', [claimingOrganization]);
    await pool.end();
});

describe('durable directory identities and field evidence', () => {
    it('persists many-to-many, remote and confidential services; replays without duplicate rows or renewed review', async () => {
        const value = graph();
        expect(await persistResourceDirectory(pool, value, collector)).toEqual({ inserted: 11, replayed: false });
        expect(await persistResourceDirectory(pool, value, collector)).toEqual({ inserted: 0, replayed: true });
        const claims = await readDirectoryAssertions(pool, 'service', entity('food'));
        expect(claims).toHaveLength(2);
        expect(claims.filter(item => currentDirectoryAssertion(item, new Date('2026-09-20')))).toHaveLength(1);
        expect(claims.filter(item => currentDirectoryAssertion(item, new Date('2026-11-01')))).toHaveLength(0);
        expect(await readDirectoryAssertions(pool, 'place', entity('site-a'))).toEqual([]);
        expect((await pool.query('SELECT COUNT(*)::int AS count FROM directory_service_locations WHERE service_id=$1', [entity('phone')])).rows[0].count).toBe(0);
    });
    it('restricts evidence to reviewers and pages competing claims without selecting a winner', async () => {
        const did = 'did:example:' + randomUUID();
        const service = new SourceRefreshService(pool);
        const input = { subjectType: 'service', subjectId: entity('phone') };
        const value = graph();
        value.assertions = Array.from({ length: 26 }, (_, i) => ({
            ...value.assertions[i % 2]!, id: entity('phone-' + String(i).padStart(2, '0')),
            subjectId: input.subjectId,
            evidence: { ...value.assertions[i % 2]!.evidence, expiresAt: '2099-01-01T00:00:00Z' },
        }));
        await persistResourceDirectory(pool, value, collector);
        await expect(service.directoryEvidence(did, input)).rejects.toMatchObject({ code: 'REVIEWER_REQUIRED' });
        await pool.query("INSERT INTO platform_roles(did,role,updated_by,updated_at) VALUES($1,'moderator',$1,NOW())", [did]);
        try {
            const first = await service.directoryEvidence(did, input);
            expect(first.items).toHaveLength(25);
            expect(first.items.filter(item => item.current)).toHaveLength(13);
            expect(first.nextCursor).toBe(entity('phone-24'));
            const last = await service.directoryEvidence(did, { ...input, after: first.nextCursor });
            expect(last.items).toEqual([{ assertion: value.assertions[25], review: null, current: false,
                collectedBy: { kind: 'source', name: 'test-import' } }]);
            expect(last.nextCursor).toBeNull();
            await expect(service.directoryEvidence(did, { ...input, did })).rejects.toThrow();
        } finally { await pool.query('DELETE FROM platform_roles WHERE did=$1', [did]); }
    });
    it('rolls back the entire graph on a changed assertion and preserves its original confirmation', async () => {
        const value = graph();
        await persistResourceDirectory(pool, value, collector);
        value.organizations.push({ id: entity('rolled-back-org'), name: 'Must roll back' });
        value.assertions[0]!.evidence.confirmedAt = '2026-09-21T00:00:00Z';
        await expect(persistResourceDirectory(pool, value, collector)).rejects.toThrow('explicit review');
        expect((await pool.query('SELECT 1 FROM directory_organizations WHERE id=$1', [entity('rolled-back-org')])).rowCount).toBe(0);
        expect((await readDirectoryAssertions(pool, 'service', entity('food')))[0]!.evidence.confirmedAt).toBe(evidence.confirmedAt);
    });
    it('enforces typed relationship foreign keys and detects corrupt evidence on readback', async () => {
        await persistResourceDirectory(pool, graph(), collector);
        await expect(pool.query(`INSERT INTO directory_service_locations(id,service_id,place_id,payload,content_sha256)
            VALUES($1,$2,$3,'{}',$4)`, [entity('bad-link'), entity('phone'), entity('missing-place'), 'a'.repeat(64)]))
            .rejects.toThrow('foreign key');
        const client = await pool.connect();
        try {
            await client.query('BEGIN');
            // The original store is preserved by rollback; read through this transaction to observe corruption.
            await client.query("UPDATE directory_assertions SET content_sha256=$2 WHERE id=$1", [entity('cost-one'), '0'.repeat(64)]);
            await expect(readDirectoryAssertions(client, 'service', entity('food'))).rejects.toThrow('hash mismatch');
        } finally { await client.query('ROLLBACK'); client.release(); }
    });
    it('previews, pages and replays legacy backfill without changing old profiles, listings or evidence dates', async () => {
        const profile = { version: 1, organizationName: 'Legacy provider', services: [{ id: 'food', name: 'Food', eligibility: [],
            cost: { value: 'Free', evidence: { sourceUrl: evidence.sourceUrl, sourceName: evidence.sourceName,
                confirmedAt: evidence.confirmedAt, expiresAt: evidence.expiresAt, reviewStatus: 'reviewed' } } }] };
        for (const suffix of ['legacy-a', 'legacy-b']) {
            await pool.query(`INSERT INTO public_resource_listings(resource_uri,source_name,source_url,source_retrieved_at,
                source_snapshot,source_expires_at,street_address,postal_code,latitude,longitude,public_access)
                VALUES($1,'Publisher',$2,'2026-09-01','{"name":"Legacy site"}','2026-10-01','Public address','60601',41,-87,'Public')`,
            [entity(suffix), evidence.sourceUrl]);
            await pool.query('INSERT INTO resource_service_profiles(resource_uri,profile,updated_at) VALUES($1,$2,$3)',
                [entity(suffix), JSON.stringify(profile), evidence.observedAt]);
        }
        const before = (await pool.query('SELECT * FROM resource_service_profiles WHERE resource_uri=$1', [entity('legacy-a')])).rows[0];
        const first = await backfillResourceDirectory(pool, { limit: 1, afterUri: prefix });
        expect(first.mode).toBe('preview');
        expect(first.nextAfterUri).toBe(entity('legacy-a'));
        expect((await pool.query('SELECT 1 FROM directory_services WHERE id=$1', [`legacy:${entity('legacy-a')}:service:food`])).rowCount).toBe(0);
        const applied = await backfillResourceDirectory(pool, { mode: 'persist', limit: 1, afterUri: prefix });
        expect(applied.profiles[0]).toMatchObject({ inserted: 5, replayed: false });
        expect((await backfillResourceDirectory(pool, { mode: 'persist', limit: 1, afterUri: prefix })).profiles[0]).toMatchObject({ inserted: 0, replayed: true });
        expect((await backfillResourceDirectory(pool, { mode: 'preview', limit: 1, afterUri: first.nextAfterUri })).profiles[0]!.resourceUri).toBe(entity('legacy-b'));
        expect((await pool.query('SELECT * FROM resource_service_profiles WHERE resource_uri=$1', [entity('legacy-a')])).rows[0]).toEqual(before);
        const assertion = (await readDirectoryAssertions(pool, 'service', `legacy:${entity('legacy-a')}:service:food`))[0]!;
        expect(assertion.evidence).toMatchObject({ confirmedAt: evidence.confirmedAt, expiresAt: evidence.expiresAt,
            observedAt: '2026-09-20T00:00:00.000Z', rawSha256: null });
        expect(assertion.evidence.sourceId).toMatch(/^legacy-url:/);
        // The old application can still update its profile and history after backfill.
        await pool.query('UPDATE resource_service_profiles SET revision=revision+1 WHERE resource_uri=$1', [entity('legacy-a')]);
        expect((await pool.query('SELECT revision FROM resource_service_profiles WHERE resource_uri=$1', [entity('legacy-a')])).rows[0].revision).toBe(2);
        expect((await pool.query('SELECT profile FROM resource_service_profile_history WHERE resource_uri=$1 AND revision=1', [entity('legacy-a')])).rows[0].profile).toEqual(profile);
    });
});

describe('reviewer decisions on directory evidence', () => {
    const service = new SourceRefreshService(pool);
    const reviewer = 'did:example:' + randomUUID();
    const affiliated = 'did:example:' + randomUUID();
    const listing = entity('claimed-listing');
    const legacyPhone = `legacy:${listing}:service:phone`;
    const open = { ...evidence, reviewState: 'pending', conflictState: 'none', expiresAt: '2099-01-01T00:00:00Z' };
    const claim = (name: string, subjectId: string, patch: Record<string, unknown> = {}) => ({
        id: entity(name), subjectType: 'service', subjectId, field: 'cost', value: name, evidence: { ...open, ...patch } });
    const decide = (did: string, assertion: string, decision: string, expectedRevision: number) =>
        service.decideDirectoryEvidence(did, { assertionId: entity(assertion), decision, expectedRevision,
            reason: `Compared the ${decision} against the publisher page.` });
    const history = async (assertion: string) => (await pool.query(
        'SELECT revision,reviewer_did,reason,review_state,conflict_state FROM directory_assertion_reviews WHERE assertion_id=$1 ORDER BY revision',
        [entity(assertion)])).rows;

    it('records decisions over immutable evidence and qualifies only the reviewed alternative', async () => {
        await persistResourceDirectory(pool, resourceDirectorySchema.parse({ version: 1, organizations: [],
            places: [{ id: entity('claimed-site'), name: 'Claimed site', visibility: 'public', legacyResourceUri: listing }],
            services: [{ id: entity('meals'), name: 'Meals', delivery: 'in-person' },
                { id: legacyPhone, name: 'Phone line', delivery: 'remote' },
                { id: entity('advice-line'), name: 'Advice line', delivery: 'remote' }],
            serviceLocations: [{ id: entity('meals-site'), serviceId: entity('meals'), placeId: entity('claimed-site') }],
            assertions: [claim('meals-cost', entity('meals')), claim('phone-cost', legacyPhone),
                claim('advice-a', entity('advice-line'), { conflictState: 'open' }),
                claim('advice-b', entity('advice-line'), { sourceId: 'publisher-two', conflictState: 'open' }),
                claim('advice-old', entity('advice-line'), { expiresAt: '2026-10-01T00:00:00Z' }),
                claim('advice-undated', entity('advice-line'), { confirmedAt: null, expiresAt: null })],
        }), collector);
        await expect(decide(reviewer, 'advice-a', 'accept', 0)).rejects.toMatchObject({ code: 'REVIEWER_REQUIRED' });
        await expect(service.decideDirectoryEvidence(reviewer, { assertionId: entity('advice-a'), decision: 'reject',
            expectedRevision: 0, reason: 'A body cannot name the reviewer.', reviewerDid: affiliated })).rejects.toBeInstanceOf(ZodError);
        await pool.query("INSERT INTO platform_roles(did,role,updated_by,updated_at) VALUES($1,'moderator',$1,NOW()),($2,'moderator',$2,NOW())",
            [reviewer, affiliated]);

        await expect(decide(reviewer, 'advice-a', 'accept', 0)).rejects.toMatchObject({ code: 'DIRECTORY_DECISION_NOT_ALLOWED' });
        await expect(decide(reviewer, 'advice-old', 'accept', 0)).rejects.toMatchObject({ code: 'DIRECTORY_DECISION_NOT_ALLOWED' });
        await expect(decide(reviewer, 'advice-undated', 'accept', 0)).rejects.toMatchObject({ code: 'DIRECTORY_DECISION_NOT_ALLOWED' });
        await expect(decide(reviewer, 'missing', 'reject', 0)).rejects.toMatchObject({ code: 'DIRECTORY_ASSERTION_NOT_FOUND' });
        expect((await decide(reviewer, 'advice-b', 'reject', 0)).review).toMatchObject({ revision: 1, reviewState: 'rejected', conflictState: 'open' });
        expect((await decide(reviewer, 'advice-a', 'resolve-conflict', 0)).current).toBe(false);
        const accepted = await decide(reviewer, 'advice-a', 'accept', 1);
        expect(accepted).toMatchObject({ current: true, review: { revision: 2, decision: 'accept', reviewState: 'reviewed',
            conflictState: 'resolved', reviewerDid: reviewer } });
        await expect(decide(reviewer, 'advice-a', 'reject', 1)).rejects.toMatchObject({ code: 'DIRECTORY_ASSERTION_CHANGED' });

        const page = await service.directoryEvidence(reviewer, { subjectType: 'service', subjectId: entity('advice-line') });
        const byId = new Map(page.items.map(item => [item.assertion.id, item]));
        expect(byId.get(entity('advice-a'))).toMatchObject({ current: true, review: { revision: 2 } });
        expect(byId.get(entity('advice-b'))).toMatchObject({ current: false, review: { reviewState: 'rejected' } });
        expect(byId.get(entity('advice-old'))).toMatchObject({ current: false, review: null });
        // Intake evidence and its dates are never rewritten by a decision.
        expect(byId.get(entity('advice-a'))!.assertion.evidence).toEqual({ ...open, conflictState: 'open' });
        expect(await history('advice-a')).toMatchObject([{ revision: 1, conflict_state: 'resolved' }, { revision: 2, review_state: 'reviewed' }]);
    });

    it('serializes concurrent decisions on the same revision', async () => {
        const holder = await pool.connect();
        let results: PromiseSettledResult<unknown>[];
        try {
            await holder.query('BEGIN');
            await holder.query('SELECT 1 FROM directory_assertions WHERE id=$1 FOR UPDATE', [entity('advice-old')]);
            const racing = Promise.allSettled([decide(reviewer, 'advice-old', 'reject', 0), decide(reviewer, 'advice-old', 'flag-conflict', 0)]);
            // Both decisions must be queued on the assertion lock before it is released.
            let waiting = 0;
            for (let attempt = 0; attempt < 100 && waiting < 2; attempt++) {
                await new Promise(resolve => setTimeout(resolve, 20));
                waiting = (await pool.query(`SELECT count(*)::int AS count FROM pg_stat_activity
                    WHERE wait_event_type='Lock' AND query LIKE '%FROM directory_assertions WHERE id=$1 FOR UPDATE%'`)).rows[0].count;
            }
            expect(waiting).toBe(2);
            await holder.query('COMMIT');
            results = await racing;
        } finally { holder.release(); }
        expect(results.filter(result => result.status === 'fulfilled')).toHaveLength(1);
        expect(results.find(result => result.status === 'rejected')).toMatchObject({ reason: { code: 'DIRECTORY_ASSERTION_CHANGED' } });
        expect(await history('advice-old')).toHaveLength(1);
    });

    it('requires a reviewer outside the organization that claimed a linked listing', async () => {
        await pool.query(`INSERT INTO public_resource_listings(resource_uri,source_name,source_url,source_retrieved_at,
            source_snapshot,source_expires_at,street_address,postal_code,latitude,longitude,public_access)
            VALUES($1,'Publisher',$2,'2026-09-01','{"name":"Claimed site"}','2099-01-01','Public address','60601',41,-87,'Public')`,
        [listing, evidence.sourceUrl]);
        await pool.query(`INSERT INTO organizations(organization_id,slug,name,description,origin,non_endorsement_label,created_by_did,created_at,updated_at)
            VALUES($1,$2,'Claiming organization','','visitor-created','Unverified',$3,NOW(),NOW())`,
        [claimingOrganization, 'directory-review-' + claimingOrganization, affiliated]);
        await pool.query(`INSERT INTO organization_memberships(organization_id,member_did,role,status,invited_by_did,joined_at,updated_at)
            VALUES($1,$2,'owner','active',$2,NOW(),NOW())`, [claimingOrganization, affiliated]);
        await pool.query('UPDATE public_resource_listings SET claimed_by_organization_id=$2 WHERE resource_uri=$1', [listing, claimingOrganization]);
        const org = entity('claimant-org');
        const legacyOrg = `legacy:${listing}:organization`;
        const named = (name: string, subjectType: string, subjectId: string) =>
            ({ id: entity(name), subjectType, subjectId, field: 'name', value: name, evidence: open });
        await persistResourceDirectory(pool, resourceDirectorySchema.parse({ version: 1,
            organizations: [{ id: org, name: 'Claimant' }, { id: legacyOrg, name: 'Legacy claimant' }],
            places: [{ id: entity('claimed-site'), name: 'Claimed site', visibility: 'public', legacyResourceUri: listing },
                { id: entity('other-site'), name: 'Other site', visibility: 'public' }],
            services: [{ id: entity('pantry'), name: 'Pantry', organizationId: org, delivery: 'in-person' },
                { id: entity('hotline'), name: 'Hotline', organizationId: org, delivery: 'remote' },
                { id: entity('legacy-org-line'), name: 'Line', organizationId: legacyOrg, delivery: 'remote' }],
            serviceLocations: [{ id: entity('pantry-claimed'), serviceId: entity('pantry'), placeId: entity('claimed-site') },
                { id: entity('pantry-other'), serviceId: entity('pantry'), placeId: entity('other-site') }],
            assertions: [named('org-name', 'organization', org), named('claimed-site-name', 'place', entity('claimed-site')),
                named('other-site-name', 'place', entity('other-site')), named('pantry-other-name', 'service-location', entity('pantry-other')),
                named('hotline-name', 'service', entity('hotline')), named('legacy-org-line-name', 'service', entity('legacy-org-line'))],
        }), collector);
        // Every shape reaches the claimed listing: through a place reference, a legacy identity, the
        // organization's other services, or a service's other sites.
        for (const assertion of ['meals-cost', 'phone-cost', 'org-name', 'claimed-site-name', 'other-site-name',
            'pantry-other-name', 'hotline-name', 'legacy-org-line-name']) {
            await expect(decide(affiliated, assertion, 'reject', 0), assertion).rejects.toMatchObject({ code: 'INDEPENDENT_REVIEW_REQUIRED' });
        }
        expect((await decide(affiliated, 'advice-undated', 'reject', 0)).review.reviewerDid).toBe(affiliated);
        const former = 'did:example:' + randomUUID();
        await pool.query("INSERT INTO platform_roles(did,role,updated_by,updated_at) VALUES($1,'moderator',$1,NOW())", [former]);
        await pool.query(`INSERT INTO organization_memberships(organization_id,member_did,role,status,invited_by_did,joined_at,updated_at)
            VALUES($1,$2,'member','removed',$3,NOW(),NOW())`, [claimingOrganization, former, affiliated]);
        try {
            expect((await decide(former, 'hotline-name', 'reject', 0)).review.reviewerDid).toBe(former);
        } finally { await pool.query('DELETE FROM platform_roles WHERE did=$1', [former]); }
        expect((await decide(reviewer, 'meals-cost', 'accept', 0)).current).toBe(true);
    });

    it('refuses a decision by the person who collected the evidence, and names nobody else', async () => {
        const mine = (name: string) => ({ version: 1, organizations: [], places: [], serviceLocations: [],
            services: [{ id: entity('walk-in'), name: 'Walk-in help', delivery: 'in-person' }], assertions: [claim(name, entity('walk-in'))] });
        await persistResourceDirectory(pool, mine('walk-in-cost'), { did: reviewer });
        // Importing the same evidence again does not change who collected it.
        expect(await persistResourceDirectory(pool, mine('walk-in-cost'), collector)).toEqual({ inserted: 0, replayed: true });
        await persistResourceDirectory(pool, mine('walk-in-old'), collector);
        await pool.query('UPDATE directory_assertions SET collector_source=NULL WHERE id=$1', [entity('walk-in-old')]);
        await expect(persistResourceDirectory(pool, mine('walk-in-new'), { did: 'nobody' })).rejects.toBeInstanceOf(ZodError);

        for (const decision of ['accept', 'reject', 'flag-conflict'])
            await expect(decide(reviewer, 'walk-in-cost', decision, 0), decision).rejects.toMatchObject({ code: 'INDEPENDENT_REVIEW_REQUIRED' });
        const seenBy = async (did: string) => Object.fromEntries((await service.directoryEvidence(did,
            { subjectType: 'service', subjectId: entity('walk-in') })).items.map(item => [item.assertion.id, item.collectedBy]));
        expect(await seenBy(reviewer)).toEqual({ [entity('walk-in-cost')]: { kind: 'you' }, [entity('walk-in-old')]: null });
        expect(await seenBy(affiliated)).toEqual({ [entity('walk-in-cost')]: { kind: 'account' }, [entity('walk-in-old')]: null });
        expect(await decide(affiliated, 'walk-in-cost', 'accept', 0)).toMatchObject({ current: true, collectedBy: { kind: 'account' } });
        expect(await decide(reviewer, 'walk-in-old', 'reject', 0)).toMatchObject({ collectedBy: null });
    });

    it("exports a reviewer's own decisions and reasons, and no one else's", async () => {
        const exported = async (did: string) => (await new AccountPrivacyService(pool).exportFor(did)) as
            { data: { directoryEvidenceDecisions: { assertion_id: string; decision: string; reason: string }[]; directoryEvidenceCollected: unknown[] } };
        const own = (await exported(reviewer)).data.directoryEvidenceDecisions;
        expect(own.filter(row => row.assertion_id === entity('advice-a'))).toMatchObject([
            { revision: 1, decision: 'resolve-conflict', conflict_state: 'resolved', reason: expect.any(String) },
            { revision: 2, decision: 'accept', review_state: 'reviewed', reason: expect.any(String) }]);
        expect(JSON.stringify(own)).not.toContain(affiliated);
        expect((await exported(affiliated)).data.directoryEvidenceDecisions).toMatchObject([
            { assertion_id: entity('advice-undated'), decision: 'reject' }, { assertion_id: entity('walk-in-cost'), decision: 'accept' }]);
        expect((await exported(reviewer)).data.directoryEvidenceCollected).toEqual([{ assertion_id: entity('walk-in-cost'), field: 'cost',
            source_url: evidence.sourceUrl, observed_at: new Date(evidence.observedAt) }]);
        expect((await exported(affiliated)).data.directoryEvidenceCollected).toEqual([]);
    });

    it('clears the reviewer, reason and collector on account deactivation and keeps the decision', async () => {
        await new AccountPrivacyService(pool).deactivate(reviewer, randomUUID());
        expect(await history('advice-a')).toMatchObject([
            { revision: 1, reviewer_did: null, reason: null, conflict_state: 'resolved' },
            { revision: 2, reviewer_did: null, reason: null, review_state: 'reviewed' }]);
        expect((await history('advice-undated'))[0]).toMatchObject({ reviewer_did: affiliated });
        expect((await pool.query('SELECT collector_did,collector_source FROM directory_assertions WHERE id=$1', [entity('walk-in-cost')])).rows)
            .toEqual([{ collector_did: null, collector_source: null }]);
        await pool.query('DELETE FROM platform_roles WHERE did=ANY($1::text[])', [[reviewer, affiliated]]);
    });
});
