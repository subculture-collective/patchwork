import { CommandPool } from '../db/command-pool.js';
import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { PostgresIdempotencyExecutor } from './idempotency-store.js';

const databaseUrl = process.env.TEST_DATABASE_URL;

describe('PostgreSQL HTTP idempotency executor', () => {
    const pool = new CommandPool({ connectionString: databaseUrl });
    const executor = new PostgresIdempotencyExecutor(pool);

    beforeAll(async () => {
        await pool.query(
            await readFile(
                new URL('../db/migrations/0003_core_operational_state.sql', import.meta.url),
                'utf8',
            ),
        );
        await pool.query(
            await readFile(
                new URL('../db/migrations/0011_http_idempotency.sql', import.meta.url),
                'utf8',
            ),
        );
        await pool.query(
            await readFile(
                new URL('../db/migrations/0013_account_deactivation.sql', import.meta.url),
                'utf8',
            ),
        );
        await pool.query(`CREATE TABLE IF NOT EXISTS idempotency_pressure_effects (
            effect_id text PRIMARY KEY,
            actor_did text NOT NULL
        )`);
    });

    beforeEach(async () => {
        await pool.query(
            'TRUNCATE http_idempotency_commands, account_deactivations',
        );
        await pool.query('TRUNCATE idempotency_pressure_effects');
    });

    afterAll(async () => pool.end());

    it('replays each local executor route without repeating its write', async () => {
        const inventory = await readFile(new URL('../../../../docs/architecture/command-ownership.md', import.meta.url), 'utf8');
        const paths = inventory.split('\n')
            .filter(row => row.startsWith('| /') && row.includes('| Local | Executor'))
            .flatMap(row => row.split('|')[1]!.trim().split(' '));
        expect(paths).toContain('/organizations');
        const put = new Set(['/account/preferences', '/organizations/members/role',
            '/organizations/resource-claims/decision', '/organizations/public-resource']);
        const routes = paths.map(pathname => ({
            pathname, method: put.has(pathname) ? 'PUT' : pathname === '/organizations/members' ? 'DELETE' : 'POST',
        }));
        routes.push({ pathname: '/notifications/email', method: 'DELETE' },
            { pathname: '/notifications/push', method: 'DELETE' },
            { pathname: '/notifications/installations', method: 'DELETE' });
        for (const route of routes) {
            const command = { ...route, actorDid: 'did:example:inventory', idempotencyKey: 'same-key', body: {} };
            const first = await executor.execute(command, async client => {
                await client.query('INSERT INTO idempotency_pressure_effects VALUES ($1, $2)',
                    [route.method + route.pathname, command.actorDid]);
                return { statusCode: 200, body: route };
            });
            expect(first.body).toEqual(route);
            await expect(executor.execute(command, async () => {
                throw new Error('Repeated effect for ' + route.pathname);
            })).resolves.toEqual(first);
        }
        expect((await pool.query('SELECT * FROM idempotency_pressure_effects')).rowCount).toBe(routes.length);
    }, 30000);

    it('rejects hidden checkouts before another transaction can commit', async () => {
        const command = {
            actorDid: 'did:example:guard', method: 'POST', pathname: '/blocks',
            idempotencyKey: 'guard-test', body: {},
        };
        const independentWrite = async () => {
            await pool.query('BEGIN');
            return { statusCode: 200, body: {} };
        };
        await expect(executor.execute(command, independentWrite)).rejects.toThrow('executor client');
        await expect(executor.execute(command, async () => {
            await pool.connect();
            return { statusCode: 200, body: {} };
        })).rejects.toThrow('executor client');
        expect(() => executor.executeProvider(command, independentWrite)).toThrow('Unregistered provider');
        await expect(executor.executeRemote(command, independentWrite)).rejects.toThrow('Unregistered remote');
        await expect(executor.executeRemote(
            { ...command, method: 'PUT', pathname: '/at/aid-posts' }, independentWrite,
        )).rejects.toThrow('Unregistered remote');
        expect((await pool.query('SELECT * FROM http_idempotency_commands')).rowCount).toBe(0);
    });

    it('executes concurrent delivery once and replays the durable response', async () => {
        const effect = vi.fn(async () => ({
            statusCode: 201,
            body: { created: true },
        }));
        const command = {
            actorDid: 'did:example:alice',
            method: 'POST',
            pathname: '/reports',
            idempotencyKey: 'report-command-1',
            body: { reason: 'spam', subjectUri: 'at://did:example:bob/x/y' },
        };

        const [first, duplicate] = await Promise.all([
            executor.execute(command, effect),
            executor.execute(command, effect),
        ]);
        expect(first).toEqual(duplicate);
        expect(effect).toHaveBeenCalledOnce();

        const restarted = new PostgresIdempotencyExecutor(pool);
        await expect(restarted.execute(command, effect)).resolves.toEqual(first);
        expect(effect).toHaveBeenCalledOnce();
        await expect(
            restarted.execute({ ...command, body: { reason: 'fraud' } }, effect),
        ).rejects.toMatchObject({ code: 'IDEMPOTENCY_KEY_REUSED' });
    });

    it('rejects new mutations for a deactivated actor', async () => {
        const actorDid = 'did:example:deactivated';
        const didHash = createHash('sha256').update(actorDid).digest('hex');
        await pool.query(
            `INSERT INTO account_deactivations (
                did_hash, command_id, result, requested_at, retention_until
             ) VALUES ($1, 'deactivated-command-test',
                       '{"status":"deactivated"}', NOW(),
                       NOW() + INTERVAL '1 year')`,
            [didHash],
        );
        const effect = vi.fn(async () => ({ statusCode: 200, body: {} }));

        await expect(
            executor.execute(
                {
                    actorDid,
                    method: 'POST',
                    pathname: '/reports',
                    idempotencyKey: 'post-deactivation-command',
                    body: {},
                },
                effect,
            ),
        ).rejects.toMatchObject({
            statusCode: 403,
            code: 'ACCOUNT_DEACTIVATED',
        });
        expect(effect).not.toHaveBeenCalled();
    });

    it('releases a constrained pool after forced rollback while concurrent actors complete', async () => {
        const constrained = new Pool({
            connectionString: databaseUrl,
            max: 1,
            connectionTimeoutMillis: 1_500,
        });
        const constrainedExecutor = new PostgresIdempotencyExecutor(constrained);
        let releaseFirst: (() => void) | undefined;
        const firstStarted = new Promise<void>(resolve => { releaseFirst = resolve; });
        let firstEffectStarted: (() => void) | undefined;
        const effectStarted = new Promise<void>(resolve => { firstEffectStarted = resolve; });
        const within = async <T>(promise: Promise<T>): Promise<T> => {
            const timeout = new Promise<never>((_, reject) => {
                setTimeout(() => reject(new Error('pressure test timed out')), 5_000);
            });
            return Promise.race([promise, timeout]);
        };
        const commandFor = (actorDid: string, idempotencyKey: string) => ({
            actorDid,
            method: 'POST',
            pathname: '/reports',
            idempotencyKey,
            body: { actorDid },
        });
        const execute = (actorDid: string, fail = false) => constrainedExecutor.execute(
            commandFor(actorDid, `pressure-${actorDid}`),
            async client => {
                await client.query(
                    'INSERT INTO idempotency_pressure_effects (effect_id, actor_did) VALUES ($1, $2)',
                    [`pressure-${actorDid}`, actorDid],
                );
                if (fail) {
                    firstEffectStarted?.();
                    await firstStarted;
                    throw new Error('forced command rollback');
                }
                return { statusCode: 201, body: { actorDid } };
            },
        );

        try {
            const failingActor = 'did:example:pressure-failure';
            const failing = execute(failingActor, true);
            await within(effectStarted);
            const actors = Array.from({ length: 4 }, (_, index) => `did:example:pressure-${index}`);
            const completed = Promise.all(actors.map(actorDid => execute(actorDid)));
            releaseFirst?.();

            await expect(within(failing)).rejects.toThrow('forced command rollback');
            await expect(within(completed)).resolves.toEqual(
                actors.map(actorDid => ({ statusCode: 201, body: { actorDid } })),
            );
            await expect(constrained.query(
                'SELECT count(*)::int AS count FROM idempotency_pressure_effects',
            )).resolves.toMatchObject({ rows: [{ count: actors.length }] });

            await expect(within(execute('did:example:pressure-release'))).resolves.toMatchObject({
                statusCode: 201,
            });
        } finally {
            await constrained.end();
        }
    });

    it('returns one response for parallel duplicates and rejects conflicting payloads', async () => {
        const constrained = new Pool({
            connectionString: databaseUrl,
            max: 1,
            connectionTimeoutMillis: 1_500,
        });
        const constrainedExecutor = new PostgresIdempotencyExecutor(constrained);
        const command = {
            actorDid: 'did:example:pressure-duplicate',
            method: 'POST',
            pathname: '/reports',
            idempotencyKey: 'pressure-duplicate-key',
            body: { reason: 'spam' },
        };
        try {
            const effect = vi.fn(async client => {
                await client.query(
                    'INSERT INTO idempotency_pressure_effects (effect_id, actor_did) VALUES ($1, $2)',
                    ['pressure-duplicate-key', command.actorDid],
                );
                return { statusCode: 201, body: { created: true } };
            });
            const duplicate = await Promise.all(
                Array.from({ length: 5 }, () => constrainedExecutor.execute(command, effect)),
            );
            expect(duplicate).toEqual(Array.from({ length: 5 }, () => ({
                statusCode: 201,
                body: { created: true },
            })));
            expect(effect).toHaveBeenCalledOnce();
            await expect(constrainedExecutor.execute({
                ...command,
                body: { reason: 'fraud' },
            }, effect)).rejects.toMatchObject({ code: 'IDEMPOTENCY_KEY_REUSED' });
            await expect(constrained.query(
                'SELECT count(*)::int AS count FROM idempotency_pressure_effects',
            )).resolves.toMatchObject({ rows: [{ count: 1 }] });
        } finally {
            await constrained.end();
        }
    });
});
