import { readFile } from 'node:fs/promises';
import { Pool } from 'pg';
import { afterAll, describe, expect, it } from 'vitest';

const databaseUrl = process.env.TEST_DATABASE_URL;

describe('database settings migration', () => {
    const pool = new Pool({ connectionString: databaseUrl });

    afterAll(async () => {
        await pool.end();
    });

    it('turns JIT off for the migrating role in this database', async () => {
        await pool.query(
            await readFile(
                new URL('./migrations/0050_disable_jit.sql', import.meta.url),
                'utf8',
            ),
        );
        const settings = await pool.query<{ setconfig: string[] }>(
            `SELECT s.setconfig
             FROM pg_db_role_setting s
             JOIN pg_roles r ON r.oid = s.setrole
             JOIN pg_database d ON d.oid = s.setdatabase
             WHERE r.rolname = current_user AND d.datname = current_database()`,
        );
        expect(settings.rows.flatMap(row => row.setconfig)).toContain('jit=off');
    });

    it('turns JIT off by default for every role in this database', async () => {
        await pool.query(
            await readFile(
                new URL('./migrations/0051_disable_jit_for_database.sql', import.meta.url),
                'utf8',
            ),
        );
        const settings = await pool.query<{ setconfig: string[] }>(
            `SELECT s.setconfig
             FROM pg_db_role_setting s
             JOIN pg_database d ON d.oid = s.setdatabase
             WHERE s.setrole = 0 AND d.datname = current_database()`,
        );
        expect(settings.rows.flatMap(row => row.setconfig)).toContain('jit=off');
    });
});
