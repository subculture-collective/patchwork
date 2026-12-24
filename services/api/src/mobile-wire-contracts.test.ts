import { readFileSync } from 'node:fs';
import type { IncomingMessage, ServerResponse } from 'node:http';
import { resourceMapResponseSchema } from '@patchwork/shared';
import type { Pool } from 'pg';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { z } from 'zod';
import { PostgresProjectionQueryService } from './query-service.js';
import { PublicHttpError, toPublicError } from './http/error-response.js';
import { createResourceMapHandler } from './http/resource-map-handler.js';

const root = new URL('../../../packages/mobile-contracts/', import.meta.url);
const read = <T = unknown>(path: string): T =>
    JSON.parse(readFileSync(new URL(path, root), 'utf8')) as T;
const schema = (name: string) => z.fromJSONSchema(
    read<Parameters<typeof z.fromJSONSchema>[0]>(`schemas/${name}.schema.json`),
);
const now = '2026-11-15T12:00:00.000Z';
const row = {
    uri: 'at://did:example:mobile-fixture/app.patchwork.aid.post/demo',
    cid: 'demo-cid', title: 'Share spare groceries',
    description: 'Fictional example for native contract tests.',
    post_type: 'offer', status: 'open', category: 'food', urgency: 'low',
    postal_code: null, county_id: null,
    latitude: null, longitude: null, precision_km: null, distance_km: null,
    record_created_at: now, record_updated_at: now, record_origin: 'synthetic',
};
const feed = async (rows: object[], state: object | null = null) => {
    const pool = { query: vi.fn().mockResolvedValue({ rows: [{
        rows, total: String(rows.length), projected_at: rows.length ? now : null, state,
    }] }) } as unknown as Pool;
    return new PostgresProjectionQueryService(pool).queryFeed(new URLSearchParams());
};

afterEach(() => vi.useRealTimers());

describe('server-owned mobile wire fixtures', () => {
    it.each(['feed-global', 'feed-area', 'feed-empty', 'feed-legacy', 'feed-additive'])(
        'validates the reader-facing %s example', name => {
            expect(schema('feed').safeParse(read(`fixtures/${name}.json`)).success).toBe(true);
        },
    );

    it.each(['error-invalid-query', 'error-auth', 'error-internal'])(
        'validates the safe %s envelope', name => {
            expect(schema('error').safeParse(read(`fixtures/${name}.json`)).success).toBe(true);
        },
    );

    it('matches current global and empty production feed presentation', async () => {
        vi.useFakeTimers({ toFake: ['Date'] });
        vi.setSystemTime(now);
        expect(await feed([row])).toEqual({ statusCode: 200, body: read('fixtures/feed-global.json') });
        expect(await feed([])).toEqual({ statusCode: 200, body: read('fixtures/feed-empty.json') });
    });

    it('matches the counts the map reads', async () => {
        vi.useFakeTimers({ toFake: ['Date'] });
        vi.setSystemTime(now);
        const fixture = read<{ total: number; aggregates: object }>('fixtures/request-map.json');
        const query = vi.fn().mockResolvedValue({ rows: [{
            rows: [row], total: String(fixture.total), projected_at: now, state: null, aggregates: fixture.aggregates,
        }] });
        const result = await new PostgresProjectionQueryService({ query } as unknown as Pool)
            .queryMap(new URLSearchParams({ pageSize: '1' }));
        expect(result).toEqual({ statusCode: 200, body: fixture });
    });

    it('matches the public addresses the map of places reads', async () => {
        const fixture = read<z.infer<typeof resourceMapResponseSchema>>('fixtures/resource-map.json');
        const pool = { query: vi.fn().mockResolvedValue({ rows: [{
            rows: [], total: String(fixture.total), projected_at: now, state: null, resource_map: fixture,
        }] }) } as unknown as Pool;
        const answer = (query: string) => new Promise<{ status: number; cache: unknown; body: unknown }>(resolve => {
            const headers: Record<string, unknown> = {};
            const response = {
                statusCode: 200,
                getHeader: (name: string) => headers[name.toLowerCase()],
                setHeader: (name: string, value: unknown) => { headers[name.toLowerCase()] = value; },
                writeHead(status: number) { response.statusCode = status; return response; },
                end: (body: string) => resolve({ status: response.statusCode, cache: headers['cache-control'], body: JSON.parse(body) }),
            };
            createResourceMapHandler(pool)({ method: 'GET', headers: {} } as IncomingMessage,
                response as unknown as ServerResponse, new URL(`https://api.example.test/query/resource-map${query}`));
        });
        expect(await answer('?mapZoom=8&west=-89&east=-86&south=41&north=43'))
            .toEqual({ status: 200, cache: 'no-store', body: fixture });
        expect(resourceMapResponseSchema.strict().parse(fixture)).toEqual(fixture);
        expect(await answer('')).toMatchObject({ status: 400, body: { error: { code: 'VIEWPORT_REQUIRED' } } });
    });

    it('canonicalizes county geometry rather than returning an arbitrary row point', async () => {
        vi.useFakeTimers({ toFake: ['Date'] });
        vi.setSystemTime(now);
        const result = await feed([{
            ...row, county_id: '17031', latitude: 1, longitude: 2,
            precision_km: 1, distance_km: 3,
        }], { latest_cursor: '7', heartbeat_at: now });
        expect(result).toEqual({ statusCode: 200, body: read('fixtures/feed-area.json') });
    });

    it('matches invalid query validation before touching the database', async () => {
        const query = vi.fn();
        const service = new PostgresProjectionQueryService({ query } as unknown as Pool);
        expect(await service.queryFeed(new URLSearchParams({ page: '0' })))
            .toEqual({ statusCode: 400, body: read('fixtures/error-invalid-query.json') });
        expect(query).not.toHaveBeenCalled();
    });

    it('matches auth errors and never publishes internal exception diagnostics', () => {
        expect(toPublicError(new PublicHttpError(
            401, 'AUTHENTICATION_REQUIRED', 'An authenticated session is required.',
        ), 'mobile-fixture-request').body).toEqual(read('fixtures/error-auth.json'));
        expect(toPublicError(new Error('private diagnostic canary'), 'mobile-fixture-request').body)
            .toEqual(read('fixtures/error-internal.json'));
    });

    it('accepts additions and unknown states while rejecting malformed required fields', () => {
        const future = read<{ results: { status: string }[] }>('fixtures/feed-additive.json');
        expect(future.results[0]?.status).toBe('future-state');
        expect(schema('feed').safeParse(future).success).toBe(true);
        const valid = read<Record<string, unknown>>('fixtures/feed-global.json');
        expect(schema('feed').safeParse({ ...valid, results: null }).success).toBe(false);
        expect(schema('feed').safeParse({ ...valid, page: 0 }).success).toBe(false);
        const { results: _results, ...missing } = valid;
        expect(schema('feed').safeParse(missing).success).toBe(false);
        expect(schema('error').safeParse({ error: { message: 'Missing code' } }).success).toBe(false);
    });
});
