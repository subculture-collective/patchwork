import { once } from 'node:events';
import { createServer, type Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { placeResourceUri } from '@patchwork/shared';
import { PostgresProjectionQueryService } from '../query-service.js';
import { createPlacePageHandler } from './place-page-handler.js';

const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL });
const service = new PostgresProjectionQueryService(pool);
const handler = createPlacePageHandler({ pool, publicOrigin: 'https://patchwork.example', queryResource: params => service.queryResource(params) });
let server: Server;
let origin = '';

const addListing = async (id: string, change: { name?: string; category?: string; latitude?: number; doubt?: string; website?: string; sourceId?: string } = {}) => {
    const uri = placeResourceUri(`/places/${id}`)!;
    const latitude = change.latitude ?? 41.85;
    await pool.query(`INSERT INTO indexer_directory_resource_projections(uri,collection,author_did_hash,name,service_area,category,verification_status,contact,searchable_text,latitude,longitude,precision_km,open_hours,operational_status,record_created_at,record_updated_at,source_cursor,source_event_id,record_origin)
        VALUES($1,'app.patchwork.directory.resource',repeat('a',64),$2,'Chicago, IL 60608',$3,'unverified',$4,'pantry',$5,-87.67,1,'Tuesday 9 to 12','unknown',NOW(),NOW(),0,$1,'sourced-public')`,
        [uri, change.name ?? 'Example pantry', change.category ?? 'food-bank', JSON.stringify({ url: change.website ?? 'https://example.org/', phone: '312-555-0100' }), latitude]);
    await pool.query(`INSERT INTO public_resource_listings(resource_uri,source_name,source_url,source_retrieved_at,source_snapshot,source_expires_at,street_address,postal_code,latitude,longitude,public_access,address_doubt)
        VALUES($1,'Example source','https://example.org','2026-12-01T00:00:00Z',$3,NOW()+INTERVAL '30 days','1 Test Street, Chicago','60608',$2,-87.67,'Public',$4)`,
        [uri, latitude, JSON.stringify({ category: change.category, sourceId: change.sourceId }), change.doubt ?? null]);
};
const page = async (id: string) => {
    const response = await fetch(`${origin}/pages/place?id=${encodeURIComponent(id)}`);
    return { status: response.status, html: await response.text() };
};

describe('pages for single listings', () => {
    beforeAll(async () => {
        await pool.query('TRUNCATE public_resource_listings,indexer_directory_resource_projections CASCADE');
        await addListing('test-pantry');
        await addListing('test-hostile', { name: '</title><script>alert(1)</script><!--# include virtual="/etc/passwd" -->', website: 'javascript:alert(1)' });
        await addListing('test-far-away', { latitude: 34 });
        await addListing('test-shelter', { category: 'shelter' });
        await addListing('test-library', { category: 'library' });
        await addListing('test-vivery', { sourceId: 'vivery-network-1' });
        await addListing('test-doubtful', { doubt: 'changed-at-source' });
        server = createServer((request, response) => {
            if (!handler(request, response, new URL(request.url ?? '/', 'http://localhost'))) response.writeHead(404).end();
        }).listen(0, '127.0.0.1');
        await once(server, 'listening');
        origin = `http://127.0.0.1:${(server.address() as { port: number }).port}`;
    });
    afterAll(async () => { server.close(); await pool.end(); });

    it('gives search engines and link previews the listing itself', async () => {
        const { status, html } = await page('test-pantry');
        expect(status).toBe(200);
        expect(html.startsWith('<!--# include virtual="/shell/head.html" --><title>Example pantry, Chicago, IL 60608 | Patchwork</title>')).toBe(true);
        expect(html).toContain('<link rel="canonical" href="https://patchwork.example/places/test-pantry">');
        expect(html).toContain('content="Food bank at 1 Test Street, Chicago. Tuesday 9 to 12"');
        expect(html).toContain('<p>Source: Example source, checked 2026-12-01.');
        expect(html).not.toContain('noindex');
        const data = JSON.parse(/<script type="application\/ld\+json">(.*?)<\/script>/.exec(html)![1]!) as Record<string, unknown>;
        expect(data).toMatchObject({ '@type': 'Place', name: 'Example pantry', address: '1 Test Street, Chicago', telephone: '312-555-0100' });
    });

    it('escapes published text, so a listing cannot add markup, a script or a server include', async () => {
        const { html } = await page('test-hostile');
        expect(html.match(/<script/g)).toHaveLength(1);
        expect(html.match(/<!--/g)).toHaveLength(1);
        expect(html).not.toContain('javascript:');
    });

    it('answers 404 for a listing that does not exist and for an unusable id', async () => {
        for (const id of ['test-missing', '../test-pantry', '']) {
            const { status, html } = await page(id);
            expect(status).toBe(404);
            expect(html).toContain('noindex');
        }
    });

    it('offers search engines only Chicago-area listings that are safe, current and allowed there', async () => {
        for (const id of ['test-far-away', 'test-shelter', 'test-library', 'test-vivery', 'test-doubtful']) {
            const { status, html } = await page(id);
            expect(status).toBe(200);
            expect(html).toContain('<meta name="robots" content="noindex">');
        }
        const response = await fetch(`${origin}/pages/sitemap-places`);
        expect(response.headers.get('content-type')).toContain('application/xml');
        const sitemap = await response.text();
        expect([...sitemap.matchAll(/<loc>(.*?)<\/loc><lastmod>(.*?)<\/lastmod>/g)].map(match => match.slice(1))).toEqual([
            ['https://patchwork.example/places/test-hostile', '2026-12-01'],
            ['https://patchwork.example/places/test-pantry', '2026-12-01'],
        ]);
    });
});
