import { Pool } from 'pg';
import { afterAll, describe, expect, it } from 'vitest';
import snapshot from './seed-data/chicago-metro-public-resources.json' with { type: 'json' };
import { parsePublicResourceCatalog } from './public-resource-catalog.js';
import { renewPublicResourceEvidence } from './public-resource-renewal.js';

const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL });
afterAll(() => pool.end());
const prefix = 'at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/';

async function insertListing(id: string, sourceResource: (typeof snapshot.resources)[number]) {
    const resource = parsePublicResourceCatalog({ ...snapshot, resources: [sourceResource] }).resources[0]!;
    const uri = `${prefix}${id}`;
    await pool.query(`INSERT INTO public_resource_listings
        (resource_uri,source_name,source_url,source_retrieved_at,source_snapshot,source_expires_at,street_address,postal_code,latitude,longitude,public_access)
        VALUES($1,$2,$3,$4,$5,$4::timestamptz+INTERVAL '90 days','1 Test Street','60608',41.85,-87.67,'Public')`,
    [uri, resource.source.name, resource.source.url, resource.source.retrievedAt, JSON.stringify(resource)]);
    await pool.query(`INSERT INTO indexer_directory_resource_projections
        (uri,collection,author_did_hash,name,service_area,category,verification_status,contact,searchable_text,operational_status,record_created_at,record_updated_at,source_cursor,source_event_id,record_origin)
        VALUES($1,'app.patchwork.directory.resource',repeat('a',64),'Renewal fixture','Chicago','other','unverified',$2,'renewal fixture','unknown',NOW(),NOW(),1,$1,'sourced-public')`,
    [uri, JSON.stringify({ url: resource.website, ...(resource.phone ? { phone: resource.phone } : {}) })]);
    await pool.query(`INSERT INTO showcase_record_metadata(entity_type,entity_key,origin,seed_version,source_name,source_url,source_retrieved_at,source_last_verified_at,non_participation_disclosure,assigned_at)
        VALUES('directory-resource',$1,'sourced-public','renewal-test',$2,$3,$4,$4,TRUE,NOW())`,
    [uri, resource.source.name, resource.source.url, resource.source.retrievedAt]);
    return uri;
}

const shownAddress = async (uri: string) =>
    (await pool.query('SELECT 1 FROM eligible_public_resource_addresses WHERE resource_uri=$1', [uri])).rowCount === 1;

describe('source evidence renewal against PostgreSQL', () => {
    it('keeps an expired address until its source contradicts it, and never a shelter', async () => {
        const moved = { ...snapshot.resources[0]!, id: 'expired-moved' };
        const gone = { ...snapshot.resources[0]!, id: 'expired-gone' };
        const shelter = { ...snapshot.resources[0]!, id: 'expired-shelter', name: 'Harbor Safe House' };
        const [movedUri, goneUri, shelterUri] = [await insertListing(moved.id, moved), await insertListing(gone.id, gone),
            await insertListing(shelter.id, shelter)];
        await pool.query("UPDATE public_resource_listings SET source_expires_at=NOW()-INTERVAL '1 day' WHERE resource_uri=ANY($1::text[])",
            [[movedUri, goneUri, shelterUri]]);
        expect([await shownAddress(movedUri), await shownAddress(goneUri), await shownAddress(shelterUri)]).toEqual([true, true, false]);

        const read = async (retrievedAt: string, streetAddress: string) => renewPublicResourceEvidence(pool, { ...snapshot,
            sources: Object.fromEntries(Object.entries(snapshot.sources).map(([key, value]) => [key, { ...value, retrievedAt }])),
            resources: [{ ...moved, streetAddress }, shelter] }, { apply: true, now: new Date(`${retrievedAt}T12:00:00Z`) });
        const updatedAt = async () => (await pool.query('SELECT updated_at FROM public_resource_listings WHERE resource_uri=$1', [movedUri])).rows;
        const before = await updatedAt();
        expect((await read('2026-10-01', '99 New Street')).addressDoubtsChanged).toBeGreaterThanOrEqual(2);
        expect([await shownAddress(movedUri), await shownAddress(goneUri)]).toEqual([false, false]);
        // Pending review items are checked against this, so a doubt must not look like an edit.
        expect(await updatedAt()).toEqual(before);
        expect((await pool.query(`SELECT details->>'after' AS after FROM public_resource_audit_events
            WHERE resource_uri=ANY($1::text[]) AND action='source-address-doubt-changed' ORDER BY 1`, [[movedUri, goneUri]])).rows)
            .toEqual([{ after: 'absent-from-source' }, { after: 'changed-at-source' }]);

        await read('2026-10-02', moved.streetAddress);
        expect(await shownAddress(movedUri)).toBe(true);
        expect(await shownAddress(goneUri)).toBe(false);
        await pool.query('DELETE FROM public_resource_listings WHERE resource_uri=ANY($1::text[])', [[movedUri, goneUri, shelterUri]]);
    });

    it('renews unchanged listings once, audits them and leaves changed listings to expire', async () => {
        const unchanged = { ...snapshot.resources[0]!, id: 'renewal-unchanged' };
        const changed = { ...snapshot.resources[1]!, id: 'renewal-changed' };
        const unchangedUri = await insertListing(unchanged.id, unchanged);
        const changedUri = await insertListing(changed.id, changed);
        const catalog = { ...snapshot,
            sources: Object.fromEntries(Object.entries(snapshot.sources).map(([key, value]) => [key, { ...value, retrievedAt: '2026-12-06' }])),
            resources: [unchanged, { ...changed, usualHours: 'Changed source hours' }],
        };
        const now = new Date('2026-12-06T12:00:00Z');
        const state = async () => (await pool.query(`SELECT l.resource_uri, l.source_retrieved_at::date::text AS retrieved,
            l.source_expires_at::date::text AS expires, l.source_snapshot, m.source_last_verified_at::date::text AS verified
            FROM public_resource_listings l JOIN showcase_record_metadata m ON m.entity_key=l.resource_uri
            WHERE l.resource_uri = ANY($1::text[]) ORDER BY 1`, [[changedUri, unchangedUri]])).rows;
        const before = await state();

        const preview = await renewPublicResourceEvidence(pool, catalog, { now });
        expect(preview.mode).toBe('dry-run');
        expect(preview.counts.renew).toBeGreaterThanOrEqual(1);
        expect(preview.kept).toContainEqual(expect.objectContaining({ resourceUri: changedUri, fields: ['usualHours'] }));
        expect(await state()).toEqual(before);

        const applied = await renewPublicResourceEvidence(pool, catalog, { apply: true, now });
        expect(applied.renewed).toBe(preview.counts.renew);
        const after = await state();
        const renewed = after.find(row => row.resource_uri === unchangedUri)!;
        expect(renewed).toMatchObject({ retrieved: '2026-12-06', expires: '2027-03-06', verified: '2026-12-06' });
        expect(renewed.source_snapshot).toEqual(before.find(row => row.resource_uri === unchangedUri)!.source_snapshot);
        expect(after.find(row => row.resource_uri === changedUri)).toEqual(before.find(row => row.resource_uri === changedUri));
        const audit = await pool.query(`SELECT actor_did, details FROM public_resource_audit_events
            WHERE resource_uri=$1 AND action='source-evidence-renewed'`, [unchangedUri]);
        expect(audit.rows).toEqual([{ actor_did: null, details: expect.objectContaining({ retrievedAt: '2026-12-06', sourceId: unchanged.sourceId }) }]);

        const again = await renewPublicResourceEvidence(pool, catalog, { apply: true, now });
        expect(again.renewed).toBe(0);
        expect(again.kept).toContainEqual(expect.objectContaining({ resourceUri: unchangedUri, disposition: 'not-newer' }));
    });
});
