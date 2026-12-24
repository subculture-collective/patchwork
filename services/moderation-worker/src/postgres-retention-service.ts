import type { Pool } from 'pg';

export interface ModerationRetentionResult {
    auditRecords: number;
    resolvedCases: number;
    /** Marked cases cut down to the address and the mark. */
    reducedCases: number;
    submissionReviews: number;
    notificationEvents: number;
}

/**
 * Whether the marked content is gone for good: its account was closed, or the indexer saw the
 * record deleted and has not seen it published again. A missing projection alone proves nothing,
 * because an index rebuild empties them all.
 */
const contentGone = `(
    EXISTS (
        SELECT 1 FROM account_deactivations
        WHERE did_hash = encode(sha256(convert_to(
            CASE WHEN starts_with(queue.subject_uri, 'at://')
                THEN split_part(queue.subject_uri, '/', 3)
                ELSE queue.subject_uri END, 'UTF8')), 'hex')
    ) OR (
        EXISTS (
            SELECT 1 FROM indexer_projection_tombstones
            WHERE uri_hash = encode(sha256(convert_to(queue.subject_uri, 'UTF8')), 'hex')
        )
        AND NOT EXISTS (SELECT 1 FROM indexer_aid_post_projections WHERE uri = queue.subject_uri)
        AND NOT EXISTS (SELECT 1 FROM indexer_directory_resource_projections WHERE uri = queue.subject_uri)
        AND NOT EXISTS (SELECT 1 FROM indexer_volunteer_profile_projections WHERE uri = queue.subject_uri)
    )
)`;

export class PostgresModerationRetentionService {
    constructor(private readonly pool: Pool) {}

    async enforce(now = new Date()): Promise<ModerationRetentionResult> {
        const client = await this.pool.connect();
        try {
            await client.query('BEGIN');
            const auditRecords = await client.query(
                `DELETE FROM moderation_audit_records
                 WHERE retention_until <= $1`,
                [now.toISOString()],
            );
            const submissionReviews = await client.query(
                `DELETE FROM moderation_submission_reviews
                 WHERE retention_until <= $1`,
                [now.toISOString()],
            );
            const notificationEvents = await client.query(
                `DELETE FROM moderation_notification_events
                 WHERE retention_until <= $1`,
                [now.toISOString()],
            );
            const resolvedCases = await client.query(
                `DELETE FROM moderation_queue_items AS queue
                 WHERE queue.queue_status = 'resolved'
                   AND NOT EXISTS (
                       SELECT 1 FROM moderation_audit_records AS audit
                       WHERE audit.subject_uri = queue.subject_uri
                   )
                   AND CASE WHEN queue.visibility = 'visible'
                       THEN queue.retention_until <= $1
                       -- A reduced case has no retention date and waits for its content to go.
                       ELSE (queue.retention_until IS NULL OR queue.retention_until <= $1)
                           AND NOT queue.needs_triage AND ${contentGone}
                   END`,
                [now.toISOString()],
            );
            // The mark is a decision about content that is still published, so it stays until a
            // moderator lifts it. Nothing about people or the case stays with it.
            const reducedCases = await client.query<{ subject_uri: string }>(
                `UPDATE moderation_queue_items AS queue
                 SET reasons = '[]', latest_reason = '', report_count = 0, context = '{}',
                     reason_codes = '[]', safe_preview = '{}', automated_decision = NULL,
                     priority = 'normal', appeal_state = 'none',
                     created_at = updated_at, requested_at = updated_at,
                     attempts = 0, next_attempt_at = NULL, last_failure_code = NULL,
                     terminal_failure = FALSE, retention_until = NULL
                 WHERE queue.queue_status = 'resolved'
                   AND queue.visibility <> 'visible'
                   AND queue.retention_until <= $1
                   AND NOT EXISTS (
                       SELECT 1 FROM moderation_audit_records AS audit
                       WHERE audit.subject_uri = queue.subject_uri
                   )
                 RETURNING subject_uri`,
                [now.toISOString()],
            );
            await client.query(
                'DELETE FROM moderation_report_receipts WHERE subject_uri = ANY($1::text[])',
                [reducedCases.rows.map(row => row.subject_uri)],
            );
            await client.query('COMMIT');
            return {
                auditRecords: auditRecords.rowCount ?? 0,
                resolvedCases: resolvedCases.rowCount ?? 0,
                reducedCases: reducedCases.rowCount ?? 0,
                submissionReviews: submissionReviews.rowCount ?? 0,
                notificationEvents: notificationEvents.rowCount ?? 0,
            };
        } catch (error) {
            await client.query('ROLLBACK');
            throw error;
        } finally {
            client.release();
        }
    }
}
