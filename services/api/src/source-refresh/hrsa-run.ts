import type { Pool } from 'pg';
import chicagoSnapshot from '../db/seed-data/chicago-metro-public-resources.json' with { type: 'json' };
import { parsePublicResourceCatalog, type PublicResourceCatalogInput } from '../db/public-resource-catalog.js';
import { previewPublicResourceRefresh } from '../db/public-resource-refresh-preview.js';
import { hashRefreshValue } from '../db/public-resource-refresh.js';
import { renewPublicResourceEvidence } from '../db/public-resource-renewal.js';
import { type ArcgisFeature } from './arcgis-contract.js';
import { retainArcgisCollection } from './arcgis-evidence.js';
import { HRSA_COLLECTION_POLICY, HRSA_LOCATOR, HRSA_QUERY_URL, HRSA_SOURCE_KEY, normalizeHrsaFeatures } from './hrsa-adapter.js';
import { overlapKey } from './hrsa-preview.js';
import { PublisherValidationError } from './publisher-validation-error.js';
import { SourceRefreshService } from './source-refresh-service.js';
import { parsePausedSources, resolveSource } from './source-registry.js';
import { persistAndRenewRefresh, runSourceJob } from './source-runner.js';

export const HRSA_DATASET_URL = 'https://data.hrsa.gov/topics/health-centers/';

/**
 * The national catalog as scripts/build-national-resources.py builds it: a site at the same
 * location as a Chicago-metro listing or an earlier HRSA site (by OBJECTID) is left out, so
 * a co-located service never becomes a second listing. The source date is the retrieval day.
 */
export function buildHrsaCatalog(features: readonly ArcgisFeature[], retrievedAt: string, evidenceSha256: string) {
    const { resources } = normalizeHrsaFeatures(features);
    const objectIds = new Map(features.map(feature => [
        `hrsa-site-${String(feature.attributes.SITE_SOURCE_ID ?? '').trim().toLowerCase()}`, Number(feature.attributes.OBJECTID)]));
    const seen = new Set(chicagoSnapshot.resources.map(overlapKey));
    const kept = [...resources].sort((a, b) => objectIds.get(a.id)! - objectIds.get(b.id)!).filter(resource => {
        const key = overlapKey(resource);
        if (seen.has(key)) return false;
        seen.add(key);
        return true;
    }).sort((a, b) => a.id < b.id ? -1 : a.id > b.id ? 1 : 0);
    const catalog: PublicResourceCatalogInput = {
        scope: { name: 'United States — national health-center coverage',
            countyIds: [...new Set(kept.map(resource => resource.countyId))].sort(), sourceUrl: HRSA_LOCATOR },
        sources: { 'hrsa-national': { name: 'HRSA — national health-center service delivery sites', url: HRSA_DATASET_URL,
            apiUrl: HRSA_QUERY_URL, retrievedAt: retrievedAt.slice(0, 10), sha256: evidenceSha256 } },
        resources: kept,
    };
    try { parsePublicResourceCatalog(catalog); }
    catch { throw new PublisherValidationError('HRSA normalized catalog does not match the supported schema.'); }
    return catalog;
}

/** Retains every response before parsing; the evidence-set manifest hash identifies the run. */
export async function fetchHrsaPublisherEvidence(options: { outputDir: string; fetch?: typeof globalThis.fetch }) {
    const retained = await retainArcgisCollection(options.outputDir, HRSA_SOURCE_KEY, HRSA_COLLECTION_POLICY,
        options.fetch ? { fetcher: options.fetch } : {});
    const retrievedAt = retained.manifest.captures[0]!.retrievedAt;
    const catalog = buildHrsaCatalog(retained.features, retrievedAt, retained.manifestSha256);
    const manifest = {
        version: 1 as const, publisher: 'HRSA', datasetId: HRSA_SOURCE_KEY,
        requestUrl: HRSA_QUERY_URL, responseUrl: HRSA_QUERY_URL, retrievedAt,
        contentType: 'application/json' as const, etag: null, lastModified: null,
        rawSha256: retained.manifestSha256, rawBytes: retained.totalBytes, rowCount: catalog.resources.length,
        normalizedSha256: hashRefreshValue(catalog),
    };
    return { catalog, manifest, publisherRecords: retained.count };
}

/** Same job as CPL: persist the review queue, then renew unchanged listings from this catalog. */
export async function runHrsaSourceRefresh(options: {
    pool: Pool;
    outputDir: string;
    fetch?: typeof globalThis.fetch;
    now?: () => Date;
    delay?: (milliseconds: number) => Promise<void>;
    mode?: 'preview' | 'persist';
    paused?: ReadonlySet<string>;
}) {
    const source = resolveSource('hrsa-national');
    const result = await runSourceJob({
        pool: options.pool, source, mode: options.mode ?? 'persist',
        paused: options.paused ?? parsePausedSources(process.env.PATCHWORK_SOURCE_REFRESH_PAUSED),
        now: options.now, delay: options.delay,
        fetchEvidence: () => fetchHrsaPublisherEvidence({ outputDir: options.outputDir, fetch: options.fetch }),
        preview: evidence => {
            if (evidence.manifest.rowCount < source.minRows || evidence.manifest.rowCount > source.maxRows
                || evidence.manifest.rawBytes > source.maxBytes) {
                throw new PublisherValidationError('Publisher evidence is outside its registered complete-feed bounds.');
            }
            return previewPublicResourceRefresh(options.pool, evidence.catalog, new Date(evidence.manifest.retrievedAt));
        },
        persist: (evidence, preview) => persistAndRenewRefresh(
            () => new SourceRefreshService(options.pool).persistPreview(source.id, {
                ...evidence.manifest, adapter: source.adapter, adapterVersion: source.adapterVersion,
            }, preview),
            () => renewPublicResourceEvidence(options.pool, evidence.catalog,
                { apply: true, ...(options.now ? { now: options.now() } : {}) }),
        ),
    });
    if (result.status === 'persisted') return {
        status: result.status, runId: result.persisted.runId, candidates: result.persisted.candidates,
        replayed: result.persisted.replayed, renewed: result.persisted.renewed,
        renewalCounts: result.persisted.renewalCounts, manifestSha256: result.evidence.manifest.rawSha256,
        retrievedAt: result.evidence.manifest.retrievedAt, publisherRecords: result.evidence.publisherRecords,
        catalogRecords: result.evidence.manifest.rowCount,
    };
    if (result.status === 'previewed') return {
        status: result.status, manifest: result.evidence.manifest, publisherRecords: result.evidence.publisherRecords,
        counts: result.preview.counts,
    };
    return result;
}
