import { readFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { Pool } from 'pg';
import { planPublicResourceRefresh, type RefreshListing } from './public-resource-refresh.js';
import { refreshListingsQuery } from './public-resource-refresh-preview.js';

type Plan = ReturnType<typeof planPublicResourceRefresh>;
type Point = { latitude: number; longitude: number };

/**
 * Publisher geocoders move unchanged sites between exports, usually by less than 50 m. A move
 * under this limit with no other change renews evidence; the listing keeps its imported coordinates.
 */
export const COORDINATE_DRIFT_TOLERANCE_METERS = 100;

const metersBetween = (a: Point, b: Point) => {
    const radians = (degrees: number) => degrees * Math.PI / 180;
    const h = Math.sin(radians(b.latitude - a.latitude) / 2) ** 2 + Math.cos(radians(a.latitude))
        * Math.cos(radians(b.latitude)) * Math.sin(radians(b.longitude - a.longitude) / 2) ** 2;
    return 2 * 6_371_000 * Math.asin(Math.min(1, Math.sqrt(h)));
};

type DriftCandidate = { disposition: string; fields: readonly string[]; reasons: readonly string[];
    before: Point | null; after: Point };

/** The drift in metres when coordinates are the only change and it is within tolerance. */
export function toleratedCoordinateDrift(candidate: DriftCandidate) {
    if (candidate.disposition !== 'review' || !candidate.before || candidate.fields.length === 0
        || candidate.fields.some(field => field !== 'latitude' && field !== 'longitude')
        || candidate.reasons.some(reason => reason !== 'non-contact-change')) return undefined;
    const drift = metersBetween(candidate.before, candidate.after);
    return drift < COORDINATE_DRIFT_TOLERANCE_METERS ? drift : undefined;
}

export type AddressDoubt = 'absent-from-source' | 'changed-at-source';

const addressTextFields = ['streetAddress', 'city', 'state', 'postalCode'];

/** Whether the publisher's new record still describes the same address. */
function changedAddress(candidate: DriftCandidate): AddressDoubt | null {
    return !candidate.before || candidate.fields.some(field => addressTextFields.includes(field))
        || metersBetween(candidate.before, candidate.after) >= COORDINATE_DRIFT_TOLERANCE_METERS
        ? 'changed-at-source' : null;
}

/**
 * Source eligibility lasts 90 days from retrieval. A newer retrieval renews it only for
 * listings the refresh policy classifies as unchanged, or whose only change is coordinate
 * drift within tolerance; every other listing keeps its expiry. `addressDoubts` records, for each
 * of those, whether a newer read contradicts the address, which decides if it outlives its expiry.
 */
export function planEvidenceRenewal(plan: Plan, listings: readonly RefreshListing[]) {
    const live = new Map(listings.map(listing => [listing.resourceUri, listing]));
    const renewals: { resourceUri: string; sourceId: string; retrievedAt: string; sha256: string;
        previousRetrievedAt: string; listingUpdatedAt: string; coordinateDriftMeters?: number }[] = [];
    const kept: { resourceUri: string; disposition: string; reasons: string[]; fields?: string[] }[] = [];
    const addressDoubts: { resourceUri: string; doubt: AddressDoubt | null }[] = [];
    const retrievals = new Map(plan.candidates.map(candidate => [candidate.after.sourceId, candidate.evidence.retrievedAt]));
    const isNewerThan = (retrievedAt: string | undefined, listing: RefreshListing) =>
        retrievedAt !== undefined && Date.parse(retrievedAt) > Date.parse(listing.sourceRetrievedAt);
    for (const candidate of plan.candidates) {
        const listing = live.get(candidate.resourceUri);
        const drift = toleratedCoordinateDrift(candidate);
        if ((candidate.disposition !== 'unchanged' && drift === undefined) || !listing) {
            kept.push({ resourceUri: candidate.resourceUri, disposition: candidate.disposition,
                reasons: candidate.reasons, fields: candidate.fields });
            if (listing && isNewerThan(candidate.evidence.retrievedAt, listing)) {
                addressDoubts.push({ resourceUri: candidate.resourceUri, doubt: changedAddress(candidate) });
            }
            continue;
        }
        if (!isNewerThan(candidate.evidence.retrievedAt, listing)) {
            kept.push({ resourceUri: candidate.resourceUri, disposition: 'not-newer', reasons: ['retrieval-not-newer'] });
            continue;
        }
        renewals.push({ resourceUri: candidate.resourceUri, sourceId: candidate.after.sourceId,
            retrievedAt: candidate.evidence.retrievedAt, sha256: candidate.evidence.sha256,
            previousRetrievedAt: listing.sourceRetrievedAt, listingUpdatedAt: listing.listingUpdatedAt,
            ...(drift === undefined ? {} : { coordinateDriftMeters: Math.round(drift * 1000) / 1000 }) });
    }
    for (const missing of plan.missing) {
        kept.push({ ...missing });
        const listing = live.get(missing.resourceUri)!;
        const { sourceId } = listing.sourceSnapshot as { sourceId: string };
        if (isNewerThan(retrievals.get(sourceId), listing)) {
            addressDoubts.push({ resourceUri: missing.resourceUri, doubt: 'absent-from-source' });
        }
    }
    const counts: Record<string, number> = { renew: renewals.length };
    for (const entry of kept) counts[entry.disposition] = (counts[entry.disposition] ?? 0) + 1;
    return { renewals, kept, counts, addressDoubts };
}

/** Dry-run by default. Renewal never changes listing content, snapshots or claims. */
export async function renewPublicResourceEvidence(pool: Pool, catalog: unknown, options: { apply?: boolean; now?: Date } = {}) {
    const now = options.now ?? new Date();
    const client = await pool.connect();
    try {
        // A row changed after the read makes the update fail instead of renewing stale state.
        await client.query('BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ');
        // Serialize with catalog imports, which take the same lock.
        await client.query("SELECT pg_advisory_xact_lock(hashtext('patchwork-public-resource-import'))");
        const listings = (await client.query<RefreshListing>(refreshListingsQuery)).rows;
        const plan = planPublicResourceRefresh(catalog, listings, now);
        const { renewals, kept, counts, addressDoubts } = planEvidenceRenewal(plan, listings);
        const summary = { mode: options.apply ? 'apply' : 'dry-run', generatedAt: plan.generatedAt,
            catalogSha256: plan.catalogSha256, counts, renewed: 0, addressDoubtsChanged: 0,
            renewedWithinCoordinateTolerance: renewals.filter(renewal => renewal.coordinateDriftMeters !== undefined).length,
            kept };
        if (!options.apply) { await client.query('ROLLBACK'); return summary; }
        for (let offset = 0; offset < renewals.length; offset += 1000) {
            const batch = renewals.slice(offset, offset + 1000);
            const uris = batch.map(renewal => renewal.resourceUri);
            const dates = batch.map(renewal => renewal.retrievedAt);
            const updated = await client.query(`UPDATE public_resource_listings l
                SET source_retrieved_at=r.retrieved::timestamptz,
                    source_expires_at=r.retrieved::timestamptz+INTERVAL '90 days', address_doubt=NULL, updated_at=NOW()
                FROM unnest($1::text[],$2::text[],$3::text[]) AS r(uri,retrieved,listing_updated)
                WHERE l.resource_uri=r.uri AND l.updated_at=r.listing_updated::timestamptz`,
            [uris, dates, batch.map(renewal => renewal.listingUpdatedAt)]);
            if (updated.rowCount !== batch.length) throw new Error('A listing changed during renewal; nothing was renewed.');
            await client.query(`UPDATE showcase_record_metadata m
                SET source_retrieved_at=r.retrieved::timestamptz, source_last_verified_at=r.retrieved::timestamptz
                FROM unnest($1::text[],$2::text[]) AS r(uri,retrieved)
                WHERE m.entity_type='directory-resource' AND m.entity_key=r.uri AND m.origin='sourced-public'`,
            [uris, dates]);
            await client.query(`INSERT INTO public_resource_audit_events(resource_uri,actor_did,action,details)
                SELECT r.uri,NULL,'source-evidence-renewed',r.details::jsonb
                FROM unnest($1::text[],$2::text[]) AS r(uri,details)`,
            [uris, batch.map(renewal => JSON.stringify({ sourceId: renewal.sourceId, retrievedAt: renewal.retrievedAt,
                previousRetrievedAt: renewal.previousRetrievedAt, sourceSha256: renewal.sha256, catalogSha256: plan.catalogSha256,
                ...(renewal.coordinateDriftMeters === undefined ? {} : { coordinateDriftMeters: renewal.coordinateDriftMeters }) }))]);
        }
        // updated_at stays: it guards listing content, and pending candidates are checked against it.
        const doubted = await client.query(`WITH latest AS (
                SELECT l.resource_uri, l.address_doubt AS before, r.doubt AS after
                FROM unnest($1::text[],$2::text[]) AS r(uri,doubt) JOIN public_resource_listings l ON l.resource_uri=r.uri
                WHERE l.address_doubt IS DISTINCT FROM r.doubt
            ), changed AS (
                UPDATE public_resource_listings l SET address_doubt=latest.after FROM latest
                WHERE l.resource_uri=latest.resource_uri
            )
            INSERT INTO public_resource_audit_events(resource_uri,actor_did,action,details)
            SELECT resource_uri,NULL,'source-address-doubt-changed',
                jsonb_build_object('before',before,'after',after,'catalogSha256',$3::text) FROM latest`,
        [addressDoubts.map(entry => entry.resourceUri), addressDoubts.map(entry => entry.doubt), plan.catalogSha256]);
        await client.query('COMMIT');
        return { ...summary, renewed: renewals.length, addressDoubtsChanged: doubted.rowCount ?? 0 };
    } catch (error) { await client.query('ROLLBACK'); throw error; }
    finally { client.release(); }
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
    const args = process.argv.slice(2);
    const files = args.filter(arg => arg !== '--apply');
    if (files.length !== 1 || files[0]!.startsWith('-')) throw new Error('Usage: resources:evidence:renew <catalog.json> [--apply]');
    if (!process.env.API_DATABASE_URL) throw new Error('API_DATABASE_URL is required.');
    const pool = new Pool({ connectionString: process.env.API_DATABASE_URL });
    try {
        const catalog: unknown = JSON.parse(await readFile(resolve(files[0]!), 'utf8'));
        console.log(JSON.stringify(await renewPublicResourceEvidence(pool, catalog, { apply: args.includes('--apply') }), null, 2));
    } catch (error) {
        // Database and connection errors carry a code and can contain connection details.
        console.error(error instanceof Error && !('code' in error) ? error.message
            : 'Source evidence renewal failed; check the database configuration.');
        process.exitCode = 1;
    } finally { await pool.end(); }
}
