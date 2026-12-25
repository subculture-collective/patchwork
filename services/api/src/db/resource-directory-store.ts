import type { Pool, PoolClient } from 'pg';
import { z } from 'zod';
import { didSchema, directoryAssertionReviewSchema, directoryAssertionSchema, profileFromReviewedEvidence, resourceDirectorySchema,
    type DirectoryAssertion, type DirectoryAssertionReview, type ResourceProfile } from '@patchwork/shared';
import { hashRefreshValue } from './public-resource-refresh.js';

const subjects = { organization: 'organization_id', place: 'place_id', service: 'service_id',
    'service-location': 'service_location_id' } as const;
type Table = 'directory_organizations' | 'directory_places' | 'directory_services'
    | 'directory_service_locations' | 'directory_assertions';

async function insertImmutable(client: PoolClient, table: Table, payload: { id: string }, extra: Record<string, unknown>) {
    // Identifiers below are code-owned, never interpolated from publisher inputs.
    const keys = ['id', 'payload', 'content_sha256', ...Object.keys(extra)];
    const digest = hashRefreshValue(payload);
    const values = [payload.id, JSON.stringify(payload), digest, ...Object.values(extra)];
    const inserted = await client.query(`INSERT INTO ${table} (${keys.join(',')})
        VALUES (${values.map((_, index) => `$${index + 1}`).join(',')}) ON CONFLICT(id) DO NOTHING`, values);
    const stored = await client.query<{ content_sha256: string; payload: unknown }>(
        `SELECT content_sha256,payload FROM ${table} WHERE id=$1`, [payload.id]);
    if (stored.rows[0]?.content_sha256 !== digest || hashRefreshValue(stored.rows[0]?.payload) !== digest)
        throw new Error('Directory identity already contains different content; explicit review is required.');
    return inserted.rowCount ?? 0;
}

/** Who collected evidence: a person's account, who then cannot decide on it, or a named automated source. */
export const directoryCollectorSchema = z.union([
    z.object({ did: didSchema.max(500) }).strict(),
    z.object({ source: z.string().regex(/^[a-z][a-z0-9-]{0,99}$/) }).strict(),
]);
export type DirectoryCollector = z.infer<typeof directoryCollectorSchema>;

/**
 * Additive immutable intake, never an ownership operation. Evidence reaches the public only after a reviewer accepts it.
 * Replaying stored evidence keeps the collector recorded first, or none.
 */
export async function persistResourceDirectory(pool: Pool, input: unknown, collectedBy: DirectoryCollector) {
    const graph = resourceDirectorySchema.parse(input);
    const collector = directoryCollectorSchema.parse(collectedBy);
    const client = await pool.connect();
    let inserted = 0;
    const sorted = <T extends { id: string }>(values: T[]) => [...values].sort((a, b) => a.id.localeCompare(b.id));
    try {
        await client.query('BEGIN');
        for (const entity of sorted(graph.organizations)) inserted += await insertImmutable(client, 'directory_organizations', entity, {});
        for (const entity of sorted(graph.places)) inserted += await insertImmutable(client, 'directory_places', entity, { visibility: entity.visibility });
        for (const entity of sorted(graph.services)) inserted += await insertImmutable(client, 'directory_services', entity,
            { organization_id: entity.organizationId ?? null, delivery: entity.delivery });
        for (const entity of sorted(graph.serviceLocations)) inserted += await insertImmutable(client, 'directory_service_locations', entity,
            { service_id: entity.serviceId, place_id: entity.placeId });
        for (const assertion of sorted(graph.assertions)) {
            const evidence = assertion.evidence;
            inserted += await insertImmutable(client, 'directory_assertions', assertion, {
                [subjects[assertion.subjectType]]: assertion.subjectId, field: assertion.field,
                source_id: evidence.sourceId, source_url: evidence.sourceUrl, raw_sha256: evidence.rawSha256,
                observed_at: evidence.observedAt, confirmed_at: evidence.confirmedAt, expires_at: evidence.expiresAt,
                review_state: evidence.reviewState, conflict_state: evidence.conflictState,
                collector_did: 'did' in collector ? collector.did : null,
                collector_source: 'source' in collector ? collector.source : null,
            });
        }
        await client.query('COMMIT');
        return { inserted, replayed: inserted === 0 };
    } catch (error) {
        await client.query('ROLLBACK');
        throw error;
    } finally { client.release(); }
}

/** Retain all competing/history rows; callers apply current-evidence qualification. */
export async function readDirectoryAssertions(pool: Pick<Pool, 'query'>, type: DirectoryAssertion['subjectType'], id: string,
    page?: { after: string | null; limit: number }) {
    const column = subjects[type];
    if (!column) throw new Error('Unknown directory subject type.');
    const result = await pool.query<{ id: string; payload: unknown; content_sha256: string }>(
        `SELECT id,payload,content_sha256 FROM directory_assertions
          WHERE ${column}=$1 AND id > $2 ORDER BY id LIMIT $3`, [id, page?.after ?? '', page?.limit ?? null]);
    return result.rows.map(row => {
        const assertion = storedAssertion(row);
        if (assertion.subjectType !== type || assertion.subjectId !== id) throw new Error('Directory assertion subject mismatch.');
        return assertion;
    });
}

function storedAssertion(row: { id: string; payload: unknown; content_sha256: string }) {
    if (hashRefreshValue(row.payload) !== row.content_sha256) throw new Error('Directory assertion hash mismatch.');
    const assertion = directoryAssertionSchema.parse(row.payload);
    if (assertion.id !== row.id) throw new Error('Directory assertion subject mismatch.');
    return assertion;
}

/** Locks one assertion for a review decision; null when it does not exist. */
export async function lockDirectoryAssertion(client: PoolClient, id: string) {
    const result = await client.query<{ id: string; payload: unknown; content_sha256: string }>(
        'SELECT id,payload,content_sha256 FROM directory_assertions WHERE id=$1 FOR UPDATE', [id]);
    return result.rows[0] ? storedAssertion(result.rows[0]) : null;
}

/** Who collected each assertion. An assertion whose collector is not recorded is absent. */
export async function readDirectoryCollectors(pool: Pick<Pool, 'query'>, ids: string[]) {
    const result = await pool.query<{ id: string; collector_did: string | null; collector_source: string | null }>(
        `SELECT id,collector_did,collector_source FROM directory_assertions
          WHERE id=ANY($1::text[]) AND num_nonnulls(collector_did,collector_source)=1`, [ids]);
    return new Map<string, DirectoryCollector>(result.rows.map(row =>
        [row.id, row.collector_did ? { did: row.collector_did } : { source: row.collector_source! }]));
}

/** The latest decision per assertion; assertions without one are absent. */
export async function readLatestDirectoryReviews(pool: Pick<Pool, 'query'>, ids: string[]) {
    const result = await pool.query<{ assertion_id: string; revision: number; decision: string; review_state: string;
        conflict_state: string; reviewer_did: string | null; reason: string | null; decided_at: Date }>(
        `SELECT DISTINCT ON (assertion_id) assertion_id,revision,decision,review_state,conflict_state,reviewer_did,reason,decided_at
           FROM directory_assertion_reviews WHERE assertion_id=ANY($1::text[]) ORDER BY assertion_id,revision DESC`, [ids]);
    return new Map(result.rows.map(row => [row.assertion_id, directoryAssertionReviewSchema.parse({
        revision: row.revision, decision: row.decision, reviewState: row.review_state, conflictState: row.conflict_state,
        reviewerDid: row.reviewer_did, reason: row.reason, decidedAt: row.decided_at.toISOString(),
    })]));
}

/**
 * Services with unexpired evidence, in ID order. A service is pending while any of that evidence
 * has no decision or has an open conflict. The listing is the public one its place names, if any.
 */
export async function readDirectoryReviewServices(pool: Pick<Pool, 'query'>, pending: boolean, page: { after: string; limit: number }) {
    const result = await pool.query<{ id: string; name: string; organization_name: string | null; expires_at: Date;
        resource_uri: string | null; listing_name: string | null }>(
        `WITH evidence AS (
             SELECT a.service_id, a.expires_at, COALESCE(r.review_state,a.review_state) AS review_state,
                    COALESCE(r.conflict_state,a.conflict_state) AS conflict_state
               FROM directory_assertions a
               LEFT JOIN LATERAL (SELECT review_state,conflict_state FROM directory_assertion_reviews
                                   WHERE assertion_id=a.id ORDER BY revision DESC LIMIT 1) r ON TRUE
              WHERE a.service_id > $1 AND a.expires_at > NOW()
         ), services AS (
             SELECT service_id, min(expires_at) AS expires_at,
                    bool_or(review_state='pending' OR (review_state='reviewed' AND conflict_state='open')) AS pending
               FROM evidence GROUP BY service_id
         )
         SELECT s.id, s.payload->>'name' AS name, o.payload->>'name' AS organization_name, e.expires_at,
                l.resource_uri, l.name AS listing_name
           FROM services e JOIN directory_services s ON s.id=e.service_id
           LEFT JOIN directory_organizations o ON o.id=s.organization_id
           LEFT JOIN LATERAL (
               SELECT listing.resource_uri, listing.source_snapshot->>'name' AS name
                 FROM directory_service_locations sl JOIN directory_places p ON p.id=sl.place_id
                 JOIN public_resource_listings listing ON listing.resource_uri=p.payload->>'legacyResourceUri'
                WHERE sl.service_id=s.id ORDER BY listing.resource_uri LIMIT 1) l ON TRUE
          WHERE e.pending=$2 ORDER BY s.id LIMIT $3`, [page.after, pending, page.limit]);
    return result.rows.map(row => ({
        id: row.id, name: row.name, organizationName: row.organization_name, expiresAt: row.expires_at.toISOString(),
        listing: row.resource_uri ? { resourceUri: row.resource_uri, name: row.listing_name } : null,
    }));
}

/** Service details a reviewer accepted, per listing. A listing without any is absent. */
export async function readReviewedServiceProfiles(pool: Pick<Pool, 'query'>, resourceUris: string[], now = new Date()) {
    const result = await pool.query<{ resource_uri: string; service_id: string; service_name: string; organization_name: string | null;
        id: string; payload: unknown; content_sha256: string; conflict_state: DirectoryAssertion['evidence']['conflictState'] }>(
        `WITH listed AS (
             SELECT u.uri, s.id AS service_id FROM unnest($1::text[]) AS u(uri)
               JOIN directory_services s ON s.organization_id='legacy:' || u.uri || ':organization'
             UNION
             SELECT u.uri, sl.service_id FROM unnest($1::text[]) AS u(uri)
               JOIN directory_service_locations sl ON sl.place_id='legacy:' || u.uri || ':place'
         )
         SELECT listed.uri AS resource_uri, s.id AS service_id, s.payload->>'name' AS service_name,
                o.payload->>'name' AS organization_name, a.id, a.payload, a.content_sha256, r.conflict_state
           FROM listed JOIN directory_services s ON s.id=listed.service_id
           LEFT JOIN directory_organizations o ON o.id=s.organization_id
           JOIN directory_assertions a ON a.service_id=s.id
           JOIN LATERAL (SELECT review_state,conflict_state FROM directory_assertion_reviews
                          WHERE assertion_id=a.id ORDER BY revision DESC LIMIT 1) r ON r.review_state='reviewed'
          ORDER BY s.id, a.id`, [resourceUris]);
    const listings = new Map<string, { organizationName?: string; services: Map<string, { id: string; name: string; assertions: DirectoryAssertion[] }> }>();
    for (const row of result.rows) {
        const assertion = storedAssertion(row);
        const listing = listings.get(row.resource_uri)
            ?? { ...(row.organization_name ? { organizationName: row.organization_name } : {}), services: new Map() };
        const service = listing.services.get(row.service_id) ?? { id: row.service_id, name: row.service_name, assertions: [] };
        service.assertions.push({ ...assertion, evidence: { ...assertion.evidence, reviewState: 'reviewed', conflictState: row.conflict_state } });
        listing.services.set(service.id, service);
        listings.set(row.resource_uri, listing);
    }
    const profiles = new Map<string, ResourceProfile>();
    for (const [resourceUri, { services, ...listing }] of listings) {
        const profile = profileFromReviewedEvidence({ resourceUri, ...listing, services: [...services.values()], now });
        if (profile) profiles.set(resourceUri, profile);
    }
    return profiles;
}

/** Appends a decision. The caller holds the assertion lock and has checked the expected revision. */
export async function appendDirectoryReview(client: PoolClient, assertionId: string,
    review: Omit<DirectoryAssertionReview, 'decidedAt'> & { reviewerDid: string; reason: string }) {
    const result = await client.query<{ decided_at: Date }>(
        `INSERT INTO directory_assertion_reviews(assertion_id,revision,decision,review_state,conflict_state,reviewer_did,reason,decided_at)
         VALUES($1,$2,$3,$4,$5,$6,$7,clock_timestamp()) RETURNING decided_at`,
        [assertionId, review.revision, review.decision, review.reviewState, review.conflictState, review.reviewerDid, review.reason]);
    return directoryAssertionReviewSchema.parse({ ...review, decidedAt: result.rows[0]!.decided_at.toISOString() });
}

/**
 * True when the reviewer is an active member of an organization that claimed a listing
 * linked to the assertion. The walk goes from the subject to its services (including
 * services at a place subject), their organizations, every service of those organizations,
 * and their locations and places. A listing is linked when any reached identity has its
 * legacy prefix or a reached place names it. Over-blocking is the safe direction.
 */
export async function directoryReviewerAffiliated(client: PoolClient, assertionId: string, did: string) {
    const claimed = await client.query<{ resource_uri: string }>(
        `SELECT l.resource_uri FROM organization_memberships m
           JOIN public_resource_listings l ON l.claimed_by_organization_id=m.organization_id
          WHERE m.member_did=$1 AND m.status='active'`, [did]);
    if (!claimed.rowCount) return false;
    const result = await client.query(
        `WITH a AS (SELECT * FROM directory_assertions WHERE id=$1),
         seed AS (
             SELECT service_id AS id FROM a WHERE service_id IS NOT NULL
             UNION SELECT sl.service_id FROM a JOIN directory_service_locations sl ON sl.id=a.service_location_id
             UNION SELECT sl.service_id FROM a JOIN directory_service_locations sl ON sl.place_id=a.place_id
         ), orgs AS (
             SELECT organization_id AS id FROM a WHERE organization_id IS NOT NULL
             UNION SELECT s.organization_id FROM directory_services s WHERE s.id IN (SELECT id FROM seed) AND s.organization_id IS NOT NULL
         ), services AS (
             SELECT id FROM seed
             UNION SELECT s.id FROM directory_services s WHERE s.organization_id IN (SELECT id FROM orgs)
         ), locations AS (
             SELECT sl.id, sl.place_id FROM directory_service_locations sl WHERE sl.service_id IN (SELECT id FROM services)
         ), places AS (
             SELECT place_id AS id FROM a WHERE place_id IS NOT NULL
             UNION SELECT place_id FROM locations
         ), reached AS (
             SELECT id FROM orgs UNION SELECT id FROM services UNION SELECT id FROM locations UNION SELECT id FROM places
         )
         SELECT 1 FROM unnest($2::text[]) AS claimed(uri)
          WHERE EXISTS (SELECT 1 FROM reached WHERE starts_with(reached.id, 'legacy:' || claimed.uri || ':'))
             OR EXISTS (SELECT 1 FROM directory_places p
                         WHERE p.id IN (SELECT id FROM places) AND p.payload->>'legacyResourceUri'=claimed.uri)
          LIMIT 1`, [assertionId, claimed.rows.map(row => row.resource_uri)]);
    return Boolean(result.rowCount);
}
