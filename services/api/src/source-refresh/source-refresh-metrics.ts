import type { Pool } from 'pg';
import { sourceKeySchema } from './source-registry.js';

export async function renderRegisteredSourceMetrics(pool: Pick<Pool, 'query'>): Promise<string> {
    const result = await pool.query<{
        source_id: string; quarantined: boolean; last_attempt_succeeded: boolean | null;
        last_attempt_timestamp: string | null; last_success_timestamp: string | null;
    }>(`SELECT source_id,s.last_attempt_succeeded,
        EXTRACT(EPOCH FROM s.last_attempt_at)::text AS last_attempt_timestamp,
        EXTRACT(EPOCH FROM s.last_success_at)::text AS last_success_timestamp,
        q.quarantine_id IS NOT NULL AS quarantined
        FROM source_refresh_operational_status s FULL JOIN
        (SELECT source_id,quarantine_id FROM source_refresh_quarantines WHERE cleared_at IS NULL) q
        USING(source_id) ORDER BY source_id`);
    const lines = [
        '# HELP patchwork_source_refresh_last_attempt_success Whether the latest scheduled source refresh completed without error.',
        '# TYPE patchwork_source_refresh_last_attempt_success gauge',
        '# HELP patchwork_source_refresh_last_attempt_timestamp_seconds Unix timestamp of the latest scheduled source refresh attempt.',
        '# TYPE patchwork_source_refresh_last_attempt_timestamp_seconds gauge',
        '# HELP patchwork_source_refresh_last_success_timestamp_seconds Unix timestamp of the latest completed source refresh.',
        '# TYPE patchwork_source_refresh_last_success_timestamp_seconds gauge',
        '# HELP patchwork_source_refresh_quarantined Whether publisher validation requires review before scheduled refresh can resume.',
        '# TYPE patchwork_source_refresh_quarantined gauge',
    ];
    for (const row of result.rows) {
        const source = sourceKeySchema.parse(row.source_id);
        const labels = `{project="patchwork",service="api",source="${source}"}`;
        lines.push(`patchwork_source_refresh_quarantined${labels} ${row.quarantined ? 1 : 0}`);
        if (row.last_attempt_succeeded !== null) lines.push(`patchwork_source_refresh_last_attempt_success${labels} ${row.last_attempt_succeeded ? 1 : 0}`);
        if (row.last_attempt_timestamp !== null) lines.push(`patchwork_source_refresh_last_attempt_timestamp_seconds${labels} ${Number(row.last_attempt_timestamp)}`);
        if (row.last_success_timestamp !== null) lines.push(`patchwork_source_refresh_last_success_timestamp_seconds${labels} ${Number(row.last_success_timestamp)}`);
    }
    return lines.join('\n');
}

/** Families from docs/data/source-policies.json; sourceFamily mirrors scripts/inventory_public_sources.py. */
export const sourceFamilies = ['cpl', 'hrsa', 'food-networks', 'hud-counseling', 'hud-pha', 'ssa', 'va', 'idhs',
    'colorado-wic', 'provider-pages'] as const;
export function sourceFamily(sourceId: string): (typeof sourceFamilies)[number] {
    if (sourceId === 'cpl') return 'cpl';
    if (sourceId === 'hrsa' || sourceId === 'hrsa-national') return 'hrsa';
    if (sourceId === 'food' || sourceId.startsWith('vivery-network-')) return 'food-networks';
    if (sourceId === 'hud-current') return 'hud-counseling';
    if (sourceId === 'hud-public-housing-authorities') return 'hud-pha';
    if (sourceId === 'ssa-field-offices') return 'ssa';
    if (sourceId === 'va-public-offices') return 'va';
    if (sourceId.startsWith('idhs-')) return 'idhs';
    if (sourceId === 'colorado-wic') return 'colorado-wic';
    return 'provider-pages';
}

/** Source evidence lasts 90 days; after that a listing shows its address as last checked, or hides it. */
export const EVIDENCE_EXPIRY_WARNING_DAYS = 14;

export async function renderEvidenceExpiryMetrics(pool: Pick<Pool, 'query'>): Promise<string> {
    const result = await pool.query<{ source_id: string | null; listings: number }>(`SELECT
        source_snapshot->>'sourceId' AS source_id, count(*)::integer AS listings
        FROM public_resource_listings
        WHERE listed AND source_expires_at > NOW() AND source_expires_at <= NOW() + make_interval(days => $1)
        GROUP BY 1`, [EVIDENCE_EXPIRY_WARNING_DAYS]);
    const counts = new Map<string, number>(sourceFamilies.map(family => [family, 0]));
    for (const row of result.rows) {
        const family = sourceFamily(row.source_id ?? '');
        counts.set(family, counts.get(family)! + row.listings);
    }
    return [
        `# HELP patchwork_public_resource_evidence_expiring_listings Listed public-source listings whose source evidence expires within ${EVIDENCE_EXPIRY_WARNING_DAYS} days, by source family.`,
        '# TYPE patchwork_public_resource_evidence_expiring_listings gauge',
        ...[...counts].map(([family, listings]) =>
            `patchwork_public_resource_evidence_expiring_listings{project="patchwork",service="api",family="${family}"} ${listings}`),
    ].join('\n');
}
