import type { Pool, PoolClient } from 'pg';
import { directoryAssertionReviewSchema, directoryAssertionSchema, resourceDirectorySchema,
    type DirectoryAssertion, type DirectoryAssertionReview } from '@patchwork/shared';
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

/** Additive immutable intake, never a publication or ownership operation. */
export async function persistResourceDirectory(pool: Pool, input: unknown) {
    const graph = resourceDirectorySchema.parse(input);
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

/** Appends a decision. The caller holds the assertion lock and has checked the expected revision. */
export async function appendDirectoryReview(client: PoolClient, assertionId: string,
    review: Omit<DirectoryAssertionReview, 'decidedAt'> & { reviewerDid: string; reason: string }) {
    const result = await client.query<{ decided_at: Date }>(
        `INSERT INTO directory_assertion_reviews(assertion_id,revision,decision,review_state,conflict_state,reviewer_did,reason)
         VALUES($1,$2,$3,$4,$5,$6,$7) RETURNING decided_at`,
        [assertionId, review.revision, review.decision, review.reviewState, review.conflictState, review.reviewerDid, review.reason]);
    return directoryAssertionReviewSchema.parse({ ...review, decidedAt: result.rows[0]!.decided_at.toISOString() });
}

/**
 * True when the reviewer is an active member of an organization that claimed a listing
 * linked to the assertion: through a legacy identity prefix or a place's listing reference.
 */
export async function directoryReviewerAffiliated(client: PoolClient, assertionId: string, did: string) {
    const result = await client.query(
        `WITH a AS (SELECT * FROM directory_assertions WHERE id=$1),
         subjects AS (
             SELECT coalesce(organization_id,place_id,service_id,service_location_id) AS id FROM a
         ), services AS (
             SELECT service_id AS id FROM a WHERE service_id IS NOT NULL
             UNION SELECT sl.service_id FROM a JOIN directory_service_locations sl ON sl.id=a.service_location_id
             UNION SELECT s.id FROM a JOIN directory_services s ON s.organization_id=a.organization_id
         ), places AS (
             SELECT place_id AS id FROM a WHERE place_id IS NOT NULL
             UNION SELECT sl.place_id FROM directory_service_locations sl WHERE sl.service_id IN (SELECT id FROM services)
         )
         SELECT 1 FROM public_resource_listings l
           JOIN organization_memberships m ON m.organization_id=l.claimed_by_organization_id
          WHERE m.member_did=$2 AND m.status='active'
            AND (EXISTS (SELECT 1 FROM subjects WHERE starts_with(subjects.id, 'legacy:' || l.resource_uri || ':'))
              OR l.resource_uri IN (SELECT p.payload->>'legacyResourceUri' FROM directory_places p WHERE p.id IN (SELECT id FROM places)))
          LIMIT 1`, [assertionId, did]);
    return Boolean(result.rowCount);
}
