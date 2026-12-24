import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import type { ModerationQueueItem } from '@patchwork/shared';
import { runModerationMigrations } from './migrate.js';
import { PostgresModerationAuditStore } from './postgres-audit-store.js';
import { PostgresModerationQueueStore } from './postgres-queue-store.js';
import { PostgresModerationRetentionService } from './postgres-retention-service.js';

const databaseUrl = process.env.TEST_DATABASE_URL;

const queued = (suffix: string, at: string): ModerationQueueItem => ({
    queueId: `retention-${suffix}`,
    subjectUri: `at://did:plc:retention/app.patchwork.aid.post/${suffix}`,
    subjectType: 'aid-post',
    reasons: ['user-report:spam'],
    latestReason: 'user-report:spam',
    reportCount: 1,
    queueStatus: 'queued',
    visibility: 'visible',
    appealState: 'none',
    createdAt: at,
    requestedAt: at,
    updatedAt: at,
    context: {},
});

describe('moderation retention enforcement', () => {
    const pool = new Pool({ connectionString: databaseUrl });
    const queue = new PostgresModerationQueueStore(pool);
    const audit = new PostgresModerationAuditStore(pool);
    const retention = new PostgresModerationRetentionService(pool);

    beforeAll(async () => {
        await runModerationMigrations({ pool });
    });

    beforeEach(async () => {
        await pool.query(
            `TRUNCATE moderation_notification_events,
                      moderation_submission_reviews,
                      moderation_audit_records,
                      moderation_queue_items,
                      account_deactivations,
                      indexer_projection_tombstones,
                      indexer_aid_post_projections
             RESTART IDENTITY CASCADE`,
        );
    });

    afterAll(async () => {
        await pool.end();
    });

    it('expires old resolved casework while preserving active and recent cases', async () => {
        const expired = queued('expired', '2026-07-01T00:00:00Z');
        const recent = queued('recent', '2026-07-10T00:00:00Z');
        const active = queued('active', '2026-06-01T00:00:00Z');
        await queue.enqueue(expired);
        await queue.enqueue(recent);
        await queue.enqueue(active);
        await audit.applyPolicyAction({
            subjectUri: expired.subjectUri,
            actorDid: 'did:plc:moderator',
            action: 'restore-visibility',
            reason: 'confirmed',
            occurredAt: '2026-07-01T01:00:00Z',
            idempotencyKey: 'retention-expired',
        });
        await audit.applyPolicyAction({
            subjectUri: recent.subjectUri,
            actorDid: 'did:plc:moderator',
            action: 'delist',
            reason: 'confirmed',
            occurredAt: '2026-07-10T01:00:00Z',
            idempotencyKey: 'retention-recent',
        });

        await expect(
            retention.enforce(new Date('2026-07-11T00:00:00Z')),
        ).resolves.toEqual({
            auditRecords: 1,
            resolvedCases: 1,
            reducedCases: 0,
            submissionReviews: 0,
            notificationEvents: 0,
        });

        await expect(queue.get(expired.subjectUri)).resolves.toBeNull();
        await expect(audit.getAuditTrail(expired.subjectUri)).resolves.toEqual([]);
        await expect(queue.get(recent.subjectUri)).resolves.toMatchObject({
            queueStatus: 'resolved',
        });
        await expect(queue.get(active.subjectUri)).resolves.toMatchObject({
            queueStatus: 'queued',
        });
    });

    const sweep = (at: string) => retention.enforce(new Date(at));
    const decide = (item: ModerationQueueItem, action: 'delist' | 'suspend-visibility' | 'restore-visibility', occurredAt: string) =>
        audit.applyPolicyAction({
            subjectUri: item.subjectUri, actorDid: 'did:plc:moderator', action, reason: 'private decision reason',
            occurredAt, idempotencyKey: `${item.queueId}-${action}-${occurredAt}`,
        });
    const projection = (uri: string) => pool.query(
        `INSERT INTO indexer_aid_post_projections(uri,collection,author_did_hash,title,description,category,urgency,status,searchable_text,record_created_at,record_updated_at,source_cursor,source_event_id)
         VALUES($1,'app.patchwork.aid.post',repeat('a',64),'Fictional','Fictional','food','low','open','fictional',NOW(),NOW(),1,$1)`, [uri]);
    const tombstone = (uri: string) => pool.query(
        "INSERT INTO indexer_projection_tombstones(uri_hash,source_cursor) VALUES(encode(sha256(convert_to($1::text,'UTF8')),'hex'),2)", [uri]);

    it('keeps a mark after the case expires, without anything about people or the case', async () => {
        const item = { ...queued('marked', '2026-07-01T00:00:00Z'), context: { reporterDid: 'did:plc:reporter', summary: 'private report note' } };
        await queue.recordReport({ subjectUri: item.subjectUri, reason: 'private report reason', reportId: 'one', requestedAt: item.requestedAt, context: item.context });
        await pool.query(`UPDATE moderation_queue_items SET reason_codes='["private-code"]', safe_preview='{"title":"private title"}',
            automated_decision='quarantined', priority='urgent', appeal_state='upheld'`);
        await decide(item, 'suspend-visibility', '2026-07-01T01:00:00Z');

        // Until the retention period ends, the case stays whole.
        expect(await sweep('2026-07-08T00:59:00Z')).toMatchObject({ reducedCases: 0, resolvedCases: 0 });
        expect(await queue.get(item.subjectUri)).toMatchObject({ reportCount: 1 });

        expect(await sweep('2026-07-08T01:01:00Z')).toMatchObject({ auditRecords: 1, reducedCases: 1, resolvedCases: 0 });
        const kept = await queue.get(item.subjectUri);
        expect(kept).toMatchObject({
            subjectUri: item.subjectUri, subjectType: 'aid-post', visibility: 'suspended', queueStatus: 'resolved', appealState: 'none',
            reasons: [], latestReason: '', reportCount: 0, context: {}, reasonCodes: [], safePreview: {}, automatedDecision: null, priority: 'normal',
            createdAt: '2026-07-01T01:00:00.000Z', requestedAt: '2026-07-01T01:00:00.000Z', updatedAt: '2026-07-01T01:00:00.000Z',
        });
        const stored = await pool.query('SELECT to_jsonb(q)::text AS row FROM moderation_queue_items q');
        expect(stored.rows[0].row).not.toMatch(/private|reporter|moderator/);
        expect((await pool.query('SELECT 1 FROM moderation_report_receipts')).rowCount).toBe(0);
        expect(await audit.getAuditTrail(item.subjectUri)).toEqual([]);

        // It never expires, and a moderator can still find it and lift the mark.
        expect(await sweep('2030-01-01T00:00:00Z')).toMatchObject({ reducedCases: 0, resolvedCases: 0 });
        expect((await queue.list()).map(row => row.subjectUri)).toEqual([item.subjectUri]);
        expect((await decide(item, 'restore-visibility', '2030-01-01T01:00:00Z')).item.visibility).toBe('visible');
        expect(await sweep('2030-01-09T00:00:00Z')).toMatchObject({ resolvedCases: 1 });
        expect(await queue.get(item.subjectUri)).toBeNull();
    });

    it('drops a kept mark once its content is deleted or its account is closed, and not before', async () => {
        const [deleted, republished, unindexed, closed] = ['deleted', 'republished', 'unindexed', 'closed'].map(name => queued(name, '2026-07-01T00:00:00Z'));
        closed!.subjectUri = 'at://did:plc:closing/app.patchwork.aid.post/closed';
        for (const item of [deleted!, republished!, unindexed!, closed!]) {
            await queue.enqueue(item);
            await decide(item, 'delist', '2026-07-01T01:00:00Z');
        }
        await projection(deleted!.subjectUri);
        await projection(republished!.subjectUri);
        await tombstone(republished!.subjectUri);
        // An index rebuild leaves no projections and no tombstones, which says nothing about the content.
        expect(await sweep('2026-07-09T00:00:00Z')).toMatchObject({ reducedCases: 4, resolvedCases: 0 });

        await pool.query('DELETE FROM indexer_aid_post_projections WHERE uri=$1', [deleted!.subjectUri]);
        await tombstone(deleted!.subjectUri);
        await pool.query(`INSERT INTO account_deactivations(did_hash,command_id,requested_at,retention_until)
            VALUES(encode(sha256('did:plc:closing'),'hex'),'closing',NOW(),'infinity')`);
        expect(await sweep('2026-07-09T01:00:00Z')).toMatchObject({ reducedCases: 0, resolvedCases: 2 });
        expect((await queue.list()).map(row => row.subjectUri).sort()).toEqual([republished!.subjectUri, unindexed!.subjectUri].sort());
    });

    it('keeps the case behind a mark whole again while a new report waits for a moderator', async () => {
        const item = queued('reported-again', '2026-07-01T00:00:00Z');
        await queue.enqueue(item);
        await decide(item, 'delist', '2026-07-01T01:00:00Z');
        await sweep('2026-07-09T00:00:00Z');
        await queue.recordReport({ subjectUri: item.subjectUri, reason: 'spam', reportId: 'later', requestedAt: '2026-08-01T00:00:00Z' });
        await tombstone(item.subjectUri);
        expect(await sweep('2026-09-01T00:00:00Z')).toMatchObject({ reducedCases: 0, resolvedCases: 0 });
        expect(await queue.get(item.subjectUri)).toMatchObject({ visibility: 'delisted', reasons: ['spam'], reportCount: 1, needsTriage: true });
    });
});
