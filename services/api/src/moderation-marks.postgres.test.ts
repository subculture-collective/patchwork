import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { createServer, type Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { AuthoringReceiptService } from './authoring-receipts.js';
import type { AuthenticatedRequest } from './http/authenticated-request.js';
import { createDiscoveryHandler } from './http/discovery-handler.js';
import { createPlacePageHandler } from './http/place-page-handler.js';
import { createResourceMapHandler } from './http/resource-map-handler.js';
import { OrganizationService } from './organization-service.js';
import { PublicResourceClaimService } from './public-resource-claim-service.js';
import { PostgresProjectionQueryService } from './query-service.js';
import { ResourceCorrectionService } from './resource-correction-service.js';
import { SavedDiscoveryService } from './saved-discovery-service.js';
import { TravelService } from './travel-service.js';

const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL });
const owner = 'did:example:marks-owner', member = 'did:example:marks-member', orgAdmin = 'did:example:marks-org-admin', orgMember = 'did:example:marks-org-member';
const organizationId = '60300000-0000-4000-8000-000000000603';
const states = ['visible', 'delisted', 'suspended'] as const;
const post = (state: string) => `at://${owner}/app.patchwork.aid.post/marks-${state}`;
const resource = (state: string) => `at://${owner}/app.patchwork.directory.resource/marks-${state}`;
const listing = (state: string) => `at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/marks-${state}`;
const profile = (state: string) => `at://${owner}/app.patchwork.volunteer.profile/marks-${state}`;
// Words only these fixtures contain, so rows other suites leave behind change no total.
const word = 'quokkafixture';
const viewers = [undefined, member, owner];

const mark = (uri: string, visibility: string, change: { queueStatus?: string } = {}) => pool.query(
    `INSERT INTO moderation_queue_items(subject_uri,queue_id,subject_type,latest_reason,queue_status,visibility)
     VALUES($1,$1,'other','fictional',$2,$3) ON CONFLICT(subject_uri) DO UPDATE SET queue_status=$2,visibility=$3`,
    [uri, change.queueStatus ?? 'resolved', visibility]);
const publishPost = (state: string) => pool.query(
    `INSERT INTO indexer_aid_post_projections(uri,collection,cid,author_did_hash,title,description,category,urgency,status,searchable_text,latitude,longitude,precision_km,postal_code,record_created_at,record_updated_at,source_cursor,source_event_id)
     VALUES($1,'app.patchwork.aid.post','cid',repeat('a',64),$2,'Fictional','food','high','open',$3,41.88,-87.63,3,'60602',NOW(),NOW(),1,$1)`,
    [post(state), `Marks ${state}`, word]);
const publishResource = async (uri: string, state: string, listed: boolean) => {
    await pool.query(
        `INSERT INTO indexer_directory_resource_projections(uri,collection,author_did_hash,name,service_area,category,verification_status,contact,searchable_text,latitude,longitude,precision_km,operational_status,record_created_at,record_updated_at,source_cursor,source_event_id,record_origin)
         VALUES($1,'app.patchwork.directory.resource',repeat('a',64),$2,'Chicago','food-bank','unverified','{"url":"https://example.org/"}',$3,41.85,-87.67,3,'open',NOW(),NOW(),1,$1,$4)`,
        [uri, `Marks ${state}`, word, listed ? 'sourced-public' : 'visitor-created']);
    if (listed) await pool.query(
        `INSERT INTO public_resource_listings(resource_uri,source_name,source_url,source_retrieved_at,source_snapshot,source_expires_at,street_address,postal_code,latitude,longitude,public_access,claimed_by_organization_id)
         VALUES($1,'Fictional source','https://example.org',NOW(),'{}',NOW()+INTERVAL '30 days','1 Fictional Way','60608',41.85,-87.67,'Public',$2)`,
        [uri, organizationId]);
};
const clear = async () => {
    const uris = states.flatMap(state => [post(state), resource(state), listing(state), profile(state)]);
    await pool.query("DELETE FROM saved_discovery WHERE owner_did LIKE 'did:example:marks-%'");
    await pool.query("DELETE FROM notification_intents WHERE recipient_did LIKE 'did:example:marks-%'");
    for (const table of ['resource_corrections', 'public_resource_claims', 'public_resource_listings', 'organization_resource_stewardships'])
        await pool.query(`DELETE FROM ${table} WHERE resource_uri=ANY($1)`, [uris]);
    for (const table of ['indexer_aid_post_projections', 'indexer_directory_resource_projections', 'indexer_volunteer_profile_projections'])
        await pool.query(`DELETE FROM ${table} WHERE uri=ANY($1)`, [uris]);
    await pool.query('DELETE FROM moderation_queue_items WHERE subject_uri=ANY($1)', [uris]);
    await pool.query('DELETE FROM organizations WHERE organization_id=$1', [organizationId]);
};

describe('content a moderator delisted or suspended', () => {
    const service = new PostgresProjectionQueryService(pool);
    let server: Server, origin = '';
    const get = async (path: string, params: Record<string, string>, viewer?: string) => {
        const response = await fetch(`${origin}${path}?${new URLSearchParams(params)}`, { headers: viewer ? { 'x-viewer': viewer } : {} });
        return { status: response.status, body: await response.json() as { total: number; hasNextPage: boolean; results: { uri: string; moderationVisibility?: string }[]; aggregates?: { requestCount: number; cells: { count: number }[] }; mapped?: number; cells?: { count: number }[]; error?: object } };
    };
    const search = { searchText: word };

    beforeAll(async () => {
        const handlers = [
            createDiscoveryHandler({ service, authenticateOptional: async request => {
                const did = request.headers['x-viewer'];
                return did ? { principal: { did } } as unknown as AuthenticatedRequest : undefined;
            } }),
            createResourceMapHandler(pool),
            createPlacePageHandler({ pool, publicOrigin: 'https://patchwork.example', queryResource: params => service.queryResource(params) }),
        ];
        server = createServer((request, response) => {
            const url = new URL(request.url ?? '/', 'http://localhost');
            if (!handlers.some(handler => handler(request, response, url))) response.writeHead(404).end();
        }).listen(0, '127.0.0.1');
        await once(server, 'listening');
        origin = `http://127.0.0.1:${(server.address() as { port: number }).port}`;
    });
    beforeEach(async () => {
        await clear();
        await pool.query(`INSERT INTO organizations(organization_id,slug,name,description,origin,non_endorsement_label,created_by_did,created_at,updated_at)
            VALUES($1,'marks-organization','Marks organization','','visitor-created','No endorsement.',$2,NOW(),NOW())`, [organizationId, orgAdmin]);
        await pool.query(`INSERT INTO organization_memberships(organization_id,member_did,role,status,invited_by_did,joined_at,updated_at)
            VALUES($1,$2,'admin','active',$2,NOW(),NOW()),($1,$3,'member','active',$2,NOW(),NOW())`, [organizationId, orgAdmin, orgMember]);
        for (const state of states) {
            await publishPost(state);
            await publishResource(resource(state), state, false);
            await publishResource(listing(state), state, true);
            await pool.query(`INSERT INTO indexer_volunteer_profile_projections(uri,collection,cid,author_did_hash,display_name,capabilities,availability,contact_preference,skills,languages,no_permanent_address,searchable_text,record_created_at,record_updated_at,source_cursor,source_event_id)
                VALUES($1,'app.patchwork.volunteer.profile','cid',repeat('a',64),$2,'["food-delivery"]','immediate','chat-only','[]','["en"]',FALSE,$3,NOW(),NOW(),1,$1)`, [profile(state), `Marks ${state}`, word]);
            for (const uri of [post(state), resource(state), listing(state), profile(state)]) await mark(uri, state);
        }
    });
    afterAll(async () => { await clear(); server.close(); await pool.end(); });

    it('is missing from posts, their map and the directory for everyone, with totals to match', async () => {
        const near = { latitude: '41.88', longitude: '-87.63', radiusKm: '25' };
        for (const viewer of viewers) {
            const feed = await get('/query/feed', search, viewer);
            expect(feed.body).toMatchObject({ total: 1, hasNextPage: false, results: [{ uri: post('visible') }] });
            expect(feed.body.results[0]).not.toHaveProperty('moderationVisibility');
            const map = await get('/query/map', { ...search, ...near }, viewer);
            expect(map.body).toMatchObject({ total: 1, results: [{ uri: post('visible') }], aggregates: { requestCount: 1 } });
            expect(map.body.aggregates!.cells.map(cell => cell.count)).toEqual([1]);
            const directory = await get('/query/directory', search, viewer);
            expect(directory.body.total).toBe(2);
            expect(directory.body.results.map(row => row.uri).sort()).toEqual([listing('visible'), resource('visible')].sort());
            const cells = await get('/query/resource-map', { ...search, mapZoom: '10', west: '-89', east: '-86', south: '41', north: '43' }, viewer);
            expect(cells.body).toMatchObject({ total: 2, mapped: 1, cells: [{ count: 1 }] });
        }
    });

    it('leaves no gaps in pages', async () => {
        await mark(post('delisted'), 'visible');
        const pages = await Promise.all(['1', '2', '3'].map(page => get('/query/feed', { ...search, pageSize: '1', page })));
        expect(pages.map(page => [page.body.total, page.body.results.length, page.body.hasNextPage])).toEqual([[2, 1, true], [2, 1, false], [2, 0, false]]);
        expect(new Set(pages.flatMap(page => page.body.results.map(row => row.uri)))).toEqual(new Set([post('visible'), post('delisted')]));
    });

    it('opens at its address when delisted, and when suspended only for its owner', async () => {
        for (const [path, address] of [['/query/aid-post', post], ['/query/directory-resource', resource]] as const) {
            const missing = await get(path, { uri: address('never-published') });
            expect(missing.status).toBe(404);
            for (const viewer of viewers) {
                const visible = await get(path, { uri: address('visible') }, viewer);
                expect(visible.body.results[0]).not.toHaveProperty('moderationVisibility');
                expect((await get(path, { uri: address('delisted') }, viewer)).body).toMatchObject({ total: 1, results: [{ uri: address('delisted'), moderationVisibility: 'delisted' }] });
                const suspended = await get(path, { uri: address('suspended') }, viewer);
                if (viewer === owner) expect(suspended).toMatchObject({ status: 200, body: { results: [{ uri: address('suspended'), moderationVisibility: 'suspended' }] } });
                else expect(suspended).toEqual({ ...missing, body: { error: { ...missing.body.error, requestId: expect.any(String) } } });
            }
        }
    });

    it('opens a claimed public listing for the people who may edit it', async () => {
        const open = (viewer?: string) => get('/query/directory-resource', { uri: listing('suspended') }, viewer);
        expect(await open(orgAdmin)).toMatchObject({ status: 200, body: { results: [{ moderationVisibility: 'suspended' }] } });
        for (const viewer of [undefined, member, orgMember]) expect((await open(viewer)).status).toBe(404);
        await pool.query("UPDATE organization_memberships SET status='removed' WHERE member_did=$1", [orgAdmin]);
        expect((await open(orgAdmin)).status).toBe(404);
    });

    it('keeps a volunteer profile in the list for its owner only, since that is where they find it', async () => {
        for (const viewer of [undefined, member]) {
            const { body } = await get('/query/volunteers', search, viewer);
            expect(body).toMatchObject({ total: 1, results: [{ uri: profile('visible') }] });
        }
        const own = await get('/query/volunteers', search, owner);
        expect(own.body.total).toBe(3);
        expect(Object.fromEntries(own.body.results.map(row => [row.uri, row.moderationVisibility]))).toEqual({
            [profile('visible')]: undefined, [profile('delisted')]: 'delisted', [profile('suspended')]: 'suspended' });
    });

    it('is not hidden by reports, and stays hidden through an edit and a second publication', async () => {
        await mark(post('visible'), 'visible', { queueStatus: 'queued' });
        expect((await get('/query/feed', search)).body.total).toBe(1);
        await pool.query("UPDATE indexer_aid_post_projections SET title='Edited',cid='cid-2',record_updated_at=NOW() WHERE uri=$1", [post('delisted')]);
        await pool.query('DELETE FROM indexer_aid_post_projections WHERE uri=$1', [post('suspended')]);
        await publishPost('suspended');
        expect((await get('/query/feed', search)).body).toMatchObject({ total: 1, results: [{ uri: post('visible') }] });
        expect((await get('/query/aid-post', { uri: post('suspended') })).status).toBe(404);
        await mark(post('suspended'), 'visible');
        expect((await get('/query/feed', search)).body.total).toBe(2);
    });

    it('stays in the owner’s list of their own posts, with the mark', async () => {
        const { requests } = await new AuthoringReceiptService(pool).list(owner, new URLSearchParams());
        expect(Object.fromEntries(requests.map(row => [row.uri, row.moderationVisibility]))).toEqual({
            [post('visible')]: undefined, [post('delisted')]: 'delisted', [post('suspended')]: 'suspended' });
    });

    it('is left out of place pages offered to search engines', async () => {
        const sitemap = await (await fetch(`${origin}/pages/sitemap-places`)).text();
        expect(sitemap.match(/marks-[a-z]+/g)).toEqual(['marks-visible']);
        const place = async (id: string) => { const response = await fetch(`${origin}/pages/place?id=${id}`); return { status: response.status, html: await response.text() }; };
        expect((await place('marks-visible')).html).not.toMatch(/noindex|removed this listing/);
        const delisted = await place('marks-delisted');
        expect(delisted.status).toBe(200);
        expect(delisted.html).toContain('noindex');
        expect(delisted.html).toContain('A moderator removed this listing from public lists.');
        expect(await place('marks-suspended')).toEqual(await place('marks-never-published'));
    });

    it('is left out of the public page of the organization that looks after it', async () => {
        await pool.query(`INSERT INTO organization_resource_stewardships(stewardship_id,organization_id,resource_uri,steward_did,status,last_reconfirmed_at,reconfirm_due_at,created_at,updated_at)
            SELECT gen_random_uuid(),$1,uri,$2,'active',NOW(),NOW()+INTERVAL '90 days',NOW(),NOW() FROM unnest($3::text[]) uri`, [organizationId, orgAdmin, states.map(resource)]);
        expect(await new OrganizationService(pool).getPublic(organizationId)).toMatchObject({ resources: [{ resourceUri: resource('visible') }] });
    });

    it('causes no alert for people who saved it or a search that found it', async () => {
        const saved = new SavedDiscoveryService(pool);
        await expect(saved.save(member, { kind: 'resource', resourceUri: resource('suspended') })).rejects.toMatchObject({ code: 'RESOURCE_NOT_FOUND' });
        for (const state of states) await mark(resource(state), 'visible');
        const items = [{ kind: 'resource', resourceUri: resource('suspended') }, { kind: 'search', search: { nearbyIntent: 'resources', text: word } }];
        for (const item of items) await saved.setAlerts(member, { id: (await saved.save(member, item)).id, enabled: true });
        const sweep = async (at: string) => {
            await pool.query("UPDATE saved_discovery SET next_check_at=NULL WHERE owner_did<>$1", [member]);
            await pool.query('UPDATE saved_discovery SET next_check_at=$2 WHERE owner_did=$1', [member, at]);
            for (let i = 0; i < items.length; i++) expect(await saved.runDigestSweep(new Date(at))).toEqual({ processed: 1 });
            return (await pool.query("SELECT 1 FROM notification_intents WHERE recipient_did=$1 AND notification_type='saved_discovery_changed'", [member])).rowCount;
        };
        expect(await sweep('2026-01-01T00:00:00Z')).toBe(0);
        await mark(resource('suspended'), 'suspended');
        await pool.query("UPDATE indexer_directory_resource_projections SET name='Changed while hidden' WHERE uri=$1", [resource('suspended')]);
        expect(await sweep('2026-01-02T00:00:00Z')).toBe(0);
        expect((await saved.list(member)).items.find(item => item.kind === 'resource')).toMatchObject({ resourceUri: resource('suspended'), name: undefined });
        await mark(resource('suspended'), 'visible');
        expect(await sweep('2026-01-03T00:00:00Z')).toBe(1);
    });

    it('answers travel plans, corrections and claims for a suspended listing as for a missing one', async () => {
        const answer = async (call: Promise<unknown>) => call.then(() => 'accepted', (error: { statusCode?: number; code?: string; message: string }) => ({ statusCode: error.statusCode, code: error.code, message: error.message }));
        await pool.query('UPDATE public_resource_listings SET claimed_by_organization_id=NULL WHERE resource_uri=ANY($1)', [states.map(listing)]);
        const fetcher = vi.fn(async () => Response.json({ data: { planConnection: { edges: [] } } }));
        const travel = (uri: string) => answer(new TravelService(pool, 'http://routing.invalid', fetcher).plan({ resourceUri: uri, origin: { latitude: 41.9, longitude: -87.6 }, dateTime: '2026-12-24T12:00:00Z' }));
        const correct = (uri: string) => answer(new ResourceCorrectionService(pool).submit({ receipt: randomBytes(32).toString('hex'), resourceUri: uri, category: 'hours', explanation: 'Fictional correction text.' }));
        const claim = (uri: string) => answer(new PublicResourceClaimService(pool).submit(orgAdmin, { resourceUri: uri, organizationId, evidence: 'Fictional evidence that the organization runs this place.' }));
        for (const ask of [travel, correct, claim]) {
            expect(await ask(listing('delisted'))).toBe('accepted');
            const missing = await ask(listing('never-published'));
            expect(missing).toMatchObject({ statusCode: 404 });
            expect(await ask(listing('suspended'))).toEqual(missing);
        }
    });
});
