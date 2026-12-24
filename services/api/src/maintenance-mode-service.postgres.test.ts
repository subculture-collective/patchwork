import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { Pool } from 'pg';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { MaintenanceModeService } from './maintenance-mode-service.js';

const databaseUrl = process.env.TEST_DATABASE_URL;

describe('MaintenanceModeService', () => {
    const schema = `maintenance_${randomUUID().replaceAll('-', '')}`;
    const adminPool = new Pool({ connectionString: databaseUrl });
    const pool = new Pool({
        connectionString: databaseUrl,
        options: `-c search_path=${schema}`,
    });

    beforeAll(async () => {
        await adminPool.query(`CREATE SCHEMA ${schema}`);
        await pool.query(await readFile(
            new URL('./db/migrations/0021_maintenance_mode.sql', import.meta.url),
            'utf8',
        ));
    });

    afterAll(async () => {
        await pool.end();
        await adminPool.query(`DROP SCHEMA ${schema} CASCADE`);
        await adminPool.end();
    });

    it('keeps rolled-back maintenance out of the live cache and audit', async () => {
        const service = new MaintenanceModeService(pool);
        await service.ensureReady();
        const client = await pool.connect();
        try {
            await client.query('BEGIN');
            const pending = await service.declare('did:plc:moderator', {
                reasonCodes: ['privacy'], publicMessage: 'New submissions are paused while checks run.',
            }, 'rolled-back', undefined, client);
            expect(pending.active).toBe(true);
            expect(service.isActive()).toBe(false);
        } finally {
            await client.query('ROLLBACK');
            client.release();
        }
        expect((await service.refresh()).active).toBe(false);
        expect((await pool.query('SELECT * FROM platform_maintenance_audit')).rowCount).toBe(0);
    });

    it('reports a pause to the mobile app as the shared fixtures say', async () => {
        const fixture = (name: string) => JSON.parse(readFileSync(new URL(
            `../../../packages/mobile-contracts/fixtures/service-status-${name}.json`, import.meta.url,
        ), 'utf8')).maintenance;
        const service = new MaintenanceModeService(pool);
        expect(service.status()).toEqual(fixture('running'));
        await service.ensureReady();
        const paused = fixture('paused');
        const client = await pool.connect();
        try {
            await client.query('BEGIN');
            const declared = await service.declare('did:plc:moderator', {
                reasonCodes: paused.reasonCodes, publicMessage: paused.publicMessage,
            }, 'mobile-pause', new Date(paused.activatedAt), client);
            expect({ ...declared, environmentOverride: false }).toEqual(paused);
        } finally {
            await client.query('ROLLBACK');
            client.release();
        }
    });

    it('durably declares and audibly resumes read-only mode across service restarts', async () => {
        const declaredAt = new Date('2026-07-28T12:00:00.000Z');
        const first = new MaintenanceModeService(pool);
        await first.ensureReady();
        const declared = await first.declare(
            'did:plc:moderator',
            {
                reasonCodes: ['privacy', 'monitoring', 'privacy'],
                publicMessage: 'New submissions are paused while checks run.',
            },
            'declare-one',
            declaredAt,
        );
        expect(declared).toMatchObject({
            active: true,
            reasonCodes: ['privacy', 'monitoring'],
            publicMessage: 'New submissions are paused while checks run.',
            version: 1,
        });

        const restarted = new MaintenanceModeService(pool);
        await restarted.ensureReady();
        expect(restarted.isActive()).toBe(true);
        const resumed = await restarted.resume(
            'did:plc:lead',
            'resume-one',
            new Date('2026-07-28T13:00:00.000Z'),
        );
        expect(resumed).toMatchObject({ active: false, version: 2 });

        const audit = await pool.query<{
            action: string;
            actor_did: string;
            retention_until: Date;
        }>(
            `SELECT action, actor_did, retention_until
               FROM platform_maintenance_audit ORDER BY occurred_at`,
        );
        expect(audit.rows.map(row => [row.action, row.actor_did])).toEqual([
            ['declare', 'did:plc:moderator'],
            ['resume', 'did:plc:lead'],
        ]);
        expect(audit.rows.every(row => row.retention_until instanceof Date)).toBe(true);
    });

    it('does not permit a database command to override the environment shutdown', async () => {
        const service = new MaintenanceModeService(pool, true);
        await service.ensureReady();
        expect(service.status()).toMatchObject({
            active: true,
            environmentOverride: true,
        });
        await expect(
            service.resume('did:plc:lead', 'resume-environment'),
        ).rejects.toThrow('MAINTENANCE_ENVIRONMENT_OVERRIDE_ACTIVE');
    });
});
