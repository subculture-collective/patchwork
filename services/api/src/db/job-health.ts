import type { Pool } from 'pg';
import type { RetentionSchedulerOptions } from './retention-scheduler.js';

export function observeJob(pool: Pool, options: RetentionSchedulerOptions, signal: AbortSignal) {
    const record = async (sql: string, values: unknown[]) => {
        try {
            await pool.query(sql, values);
        } catch {
            console.error(JSON.stringify({ event: 'job_health_write_failed', job: options.name }));
        }
    };
    return async () => {
        await record(`INSERT INTO api_job_health(name, interval_ms, attempted_at)
            VALUES ($1, $2, clock_timestamp()) ON CONFLICT (name) DO UPDATE
            SET attempted_at = clock_timestamp(), interval_ms = EXCLUDED.interval_ms`,
            [options.name, options.intervalMs]);
        const start = performance.now();
        try {
            await options.enforce();
        } catch (error) {
            await record('UPDATE api_job_health SET failures = failures + 1 WHERE name = $1', [options.name]);
            throw error;
        }
        if (!signal.aborted) {
            await record(`UPDATE api_job_health SET completed_at = clock_timestamp(),
                duration_seconds = $2 WHERE name = $1`, [options.name, (performance.now() - start) / 1000]);
        }
    };
}

export async function renderJobHealth(pool: Pool) {
    const { rows } = await pool.query(`SELECT name, interval_ms, failures, duration_seconds,
        extract(epoch FROM attempted_at) AS attempt,
        extract(epoch FROM (now() - completed_at)) AS age FROM api_job_health`);
    return rows.map(row => {
        const labels = `{project="patchwork",service="api",task="${row.name}"}`;
        return Object.entries({
            last_attempt_timestamp_seconds: row.attempt,
            completion_age_seconds: row.age ?? -1,
            duration_seconds: row.duration_seconds ?? -1,
            failures_total: row.failures,
            stale: Number(row.age === null || Number(row.age) > 2 * row.interval_ms / 1000),
        }).map(([key, value]) => `patchwork_job_${key}${labels} ${value}`).join('\n');
    }).join('\n');
}
