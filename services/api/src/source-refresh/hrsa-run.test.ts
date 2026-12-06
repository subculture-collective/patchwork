import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import chicago from '../db/seed-data/chicago-metro-public-resources.json' with { type: 'json' };
import national from '../db/seed-data/national-public-resources.json' with { type: 'json' };
import { parsePublicResourceCatalog } from '../db/public-resource-catalog.js';
import { type ArcgisFeature } from './arcgis-contract.js';
import { replayArcgisEvidence, retainArcgisCollection } from './arcgis-evidence.js';
import { HRSA_COLLECTION_POLICY, HRSA_SOURCE_KEY } from './hrsa-adapter.js';
import { PublisherValidationError } from './publisher-validation-error.js';

const renew = vi.hoisted(() => vi.fn());
const persistPreview = vi.hoisted(() => vi.fn());
const previewRefresh = vi.hoisted(() => vi.fn());
vi.mock('../db/public-resource-renewal.js', () => ({ renewPublicResourceEvidence: renew }));
vi.mock('../db/public-resource-refresh-preview.js', () => ({ previewPublicResourceRefresh: previewRefresh }));
vi.mock('./arcgis-evidence.js', async importOriginal => {
    const original = await importOriginal<typeof import('./arcgis-evidence.js')>();
    return { ...original, retainArcgisCollection: vi.fn(original.retainArcgisCollection) };
});
vi.mock('./source-refresh-service.js', () => ({ SourceRefreshService: class { persistPreview = persistPreview; } }));
vi.mock('./source-runner.js', async importOriginal => ({
    ...await importOriginal<typeof import('./source-runner.js')>(),
    // The job lock, heartbeat and quarantine have PostgreSQL tests; this runs the job's stages in order.
    runSourceJob: async (options: { fetchEvidence: () => Promise<unknown>; preview: (evidence: unknown) => Promise<unknown>;
        persist: (evidence: unknown, preview: unknown) => Promise<unknown> }) => {
        const evidence = await options.fetchEvidence();
        const preview = await options.preview(evidence);
        return { status: 'persisted', evidence, persisted: await options.persist(evidence, preview) };
    },
}));
const { buildHrsaCatalog, fetchHrsaPublisherEvidence, runHrsaSourceRefresh, HRSA_DATASET_URL } = await import('./hrsa-run.js');

const site = (id: number, overrides: Record<string, string> = {}): ArcgisFeature => ({ attributes: {
    OBJECTID: id, SITE_SOURCE_ID: `site-${id}`, SITE_NM: `Example Health Center ${id}`, HCC_STATUS_DESC: 'Active',
    HCC_LOC_DESC: 'Permanent', HCC_LOC_SETTING_DESC: 'All Other Clinic Types', APPROX_VALUE_CD: 'N',
    LOC_NAME_DESC: 'Address Level', SITE_ZIP_CD: '60601', SITE_STATE_ABBR: 'IL', STATE_COUNTY_FIPS_CD: '17031',
    SITE_ADDRESS: `${id} Example Street`, SITE_CITY: 'Chicago', SITE_URL: 'clinic.example', SITE_PHONE_NUM: null, ...overrides,
}, geometry: { x: -87.62, y: 41.88 } });

/** A complete ArcGIS publisher; the contract requires at least 10,000 records. */
function publisher(features: ArcgisFeature[]): typeof fetch {
    const fields = Object.entries(HRSA_COLLECTION_POLICY.contract.fields).map(([name, type]) => ({ name, type }));
    const byId = new Map(features.map(feature => [feature.attributes.OBJECTID as number, feature]));
    return async input => {
        const url = new URL(String(input));
        const body = url.searchParams.has('returnCountOnly') ? { count: features.length }
            : url.searchParams.has('returnIdsOnly') ? { objectIdFieldName: 'OBJECTID', objectIds: [...byId.keys()] }
                : { geometryType: 'esriGeometryPoint', spatialReference: { wkid: 4326 }, fields,
                    features: url.searchParams.get('objectIds')!.split(',').map(id => byId.get(Number(id))) };
        return new Response(JSON.stringify(body), { headers: { 'content-type': 'application/json' } });
    };
}
const sites = (count: number, eligible = count) => Array.from({ length: count }, (_, index) =>
    site(index + 1, index < eligible ? {} : { HCC_STATUS_DESC: 'Inactive' }));

/** A retained collection without network or disk, for the job-stage tests. */
const collected = (features: ArcgisFeature[]) => vi.mocked(retainArcgisCollection).mockResolvedValueOnce({
    manifestSha256: 'c'.repeat(64), manifest: { captures: [{ retrievedAt: '2026-12-07T10:00:00.000Z' }] },
    features, totalBytes: 9_883_773, count: features.length,
} as never);

const roots: string[] = [];
const temporary = async () => { const root = await mkdtemp(join(tmpdir(), 'hrsa-run-')); roots.push(root); return root; };
afterEach(async () => { await Promise.all(roots.splice(0).map(root => rm(root, { recursive: true, force: true }))); });
beforeEach(() => { renew.mockReset(); persistPreview.mockReset(); previewRefresh.mockReset(); });

describe('HRSA catalog', () => {
    it('builds the catalog the imported listings came from', () => {
        const library = chicago.resources[0]!;
        const atChicagoListing = site(7, { SITE_NM: library.name, SITE_ADDRESS: library.streetAddress, SITE_ZIP_CD: library.postalCode });
        // Two services at one location: the lower OBJECTID is kept, whatever the response order.
        const coLocatedLater = site(5, { SITE_SOURCE_ID: 'site-a', SITE_NM: 'Shared Clinic', SITE_ADDRESS: '9 Shared Avenue' });
        const coLocatedFirst = site(3, { SITE_SOURCE_ID: 'site-z', SITE_NM: 'Shared Clinic', SITE_ADDRESS: '9 Shared Ave' });
        const catalog = buildHrsaCatalog([site(1), atChicagoListing, coLocatedLater, coLocatedFirst],
            '2026-12-07T10:15:00.000Z', 'b'.repeat(64));
        expect(catalog.resources.map(resource => resource.id)).toEqual(['hrsa-site-site-1', 'hrsa-site-site-z']);
        expect(catalog.sources['hrsa-national']).toEqual({ ...national.sources['hrsa-national'], retrievedAt: '2026-12-07', sha256: 'b'.repeat(64) });
        expect(HRSA_DATASET_URL).toBe(national.sources['hrsa-national'].url);
        expect(catalog.scope).toMatchObject({ name: national.scope.name, sourceUrl: national.scope.sourceUrl, countyIds: ['17031'] });
        expect(() => parsePublicResourceCatalog(catalog)).not.toThrow();
    });
});

describe('scheduled HRSA refresh', () => {
    // One real collection: the reviewed contract requires at least 10,000 publisher records.
    it('retains every response and identifies the run by its evidence-set manifest', { timeout: 60_000 }, async () => {
        const root = await temporary();
        const evidence = await fetchHrsaPublisherEvidence({ outputDir: root, fetch: publisher(sites(10_000)) });
        const manifestPath = join(root, 'arcgis-runs', `${evidence.manifest.rawSha256}.json`);
        const manifest = JSON.parse(await readFile(manifestPath, 'utf8'));
        expect(evidence.manifest).toMatchObject({ publisher: 'HRSA', datasetId: HRSA_SOURCE_KEY, rowCount: 10_000,
            retrievedAt: manifest.captures[0].retrievedAt,
            rawBytes: manifest.captures.reduce((sum: number, capture: { blob: { rawBytes: number } }) => sum + capture.blob.rawBytes, 0) });
        expect(evidence.publisherRecords).toBe(10_000);
        expect(evidence.catalog.sources['hrsa-national']).toMatchObject({
            sha256: evidence.manifest.rawSha256, retrievedAt: evidence.manifest.retrievedAt.slice(0, 10) });
        const replay = await replayArcgisEvidence(root, evidence.manifest.rawSha256, HRSA_SOURCE_KEY, HRSA_COLLECTION_POLICY);
        expect(buildHrsaCatalog(replay.features, replay.firstRetrievedAt, evidence.manifest.rawSha256)).toEqual(evidence.catalog);
    });

    it('persists the review queue, then renews evidence from the fresh catalog', async () => {
        const now = new Date('2026-12-07T11:20:00.000Z');
        const pool = {} as never;
        previewRefresh.mockResolvedValue({ counts: { unchanged: 9_990, review: 10 } });
        persistPreview.mockResolvedValue({ runId: 'run', candidates: 10, replayed: false });
        renew.mockResolvedValue({ renewed: 9_990, counts: { renew: 9_990, review: 10 } });
        collected(sites(10_000));
        const result = await runHrsaSourceRefresh({ pool, outputDir: '/unused', now: () => now });
        expect(result).toMatchObject({ status: 'persisted', runId: 'run', candidates: 10, renewed: 9_990,
            renewalCounts: { renew: 9_990, review: 10 }, publisherRecords: 10_000, catalogRecords: 10_000 });
        const [sourceId, manifest, preview] = persistPreview.mock.calls[0]!;
        expect(sourceId).toBe('hrsa-national');
        expect(manifest).toMatchObject({ adapter: 'hrsa-health-centers', adapterVersion: '1.0.0', rawSha256: 'c'.repeat(64),
            rawBytes: 9_883_773, retrievedAt: '2026-12-07T10:00:00.000Z' });
        expect(preview).toEqual({ counts: { unchanged: 9_990, review: 10 } });
        const [catalog] = previewRefresh.mock.calls[0]!.slice(1);
        expect(renew).toHaveBeenCalledWith(pool, catalog, { apply: true, now });
        expect(persistPreview.mock.invocationCallOrder[0]).toBeLessThan(renew.mock.invocationCallOrder[0]!);
    });

    it('fails the job when renewal fails', async () => {
        previewRefresh.mockResolvedValue({ counts: {} });
        persistPreview.mockResolvedValue({ runId: 'run', candidates: 0, replayed: false });
        renew.mockRejectedValue(new Error('A listing changed during renewal; nothing was renewed.'));
        collected(sites(10_000));
        await expect(runHrsaSourceRefresh({ pool: {} as never, outputDir: '/unused' })).rejects.toThrow('changed during renewal');
    });

    it('refuses a catalog outside the registered bounds before comparing it', async () => {
        // 10,000 publisher records, but only 2,000 eligible sites: far below the usual 11,000.
        collected(sites(10_000, 2_000));
        await expect(runHrsaSourceRefresh({ pool: {} as never, outputDir: '/unused' })).rejects.toThrow(PublisherValidationError);
        expect(previewRefresh).not.toHaveBeenCalled();
        expect(persistPreview).not.toHaveBeenCalled();
        expect(renew).not.toHaveBeenCalled();
    });
});
