import { Pool } from 'pg';
import { afterAll, describe, expect, it } from 'vitest';
import { renderEvidenceExpiryMetrics } from './source-refresh-metrics.js';

const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL });
afterAll(() => pool.end());
const prefix = 'at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/expiry-metric-';
const count = (output: string) => Number(/family="colorado-wic"} (\d+)/.exec(output)![1]);

describe('source evidence expiry metric against PostgreSQL', () => {
    it('counts only listed listings that are still eligible and expire within 14 days', async () => {
        const before = count(await renderEvidenceExpiryMetrics(pool));
        // Expires in 13 days (counted), in 15 days, already expired, and unlisted: not counted.
        for (const [id, expiresInDays, listed] of [['soon', 13, true], ['later', 15, true], ['expired', -1, true], ['unlisted', 13, false]] as const) {
            await pool.query(`INSERT INTO public_resource_listings
                (resource_uri,source_name,source_url,source_retrieved_at,source_snapshot,source_expires_at,street_address,postal_code,latitude,longitude,public_access,listed)
                VALUES($1,'Colorado WIC','https://example.org/wic',NOW(),$2,NOW()+make_interval(days => $3),'1 Test Street','80202',39.75,-104.99,'Public',$4)`,
            [`${prefix}${id}`, JSON.stringify({ id, sourceId: 'colorado-wic' }), expiresInDays, listed]);
        }
        try {
            expect(count(await renderEvidenceExpiryMetrics(pool)) - before).toBe(1);
        } finally {
            await pool.query('DELETE FROM public_resource_listings WHERE resource_uri LIKE $1', [`${prefix}%`]);
        }
    });
});
