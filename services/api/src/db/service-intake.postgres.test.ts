import { randomUUID } from 'node:crypto';
import { Pool } from 'pg';
import { afterAll, describe, expect, it } from 'vitest';
import { readDirectoryAssertions } from './resource-directory-store.js';
import { importServiceIntake } from './service-intake.js';

const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL });
const prefix = `at://zzzz-intake-test/${randomUUID()}`;
const uri = `${prefix}/pantry`;
const serviceId = `legacy:${uri}:service:pantry`;
const cited = { sourceUrl: 'https://pantry.example.org/help', excerpt: 'Free food for everyone.' };
const intake = (checkedAt: string, resourceUri = uri) => ({ version: 1, services: [{
    resourceUri, organizationName: 'Pantry', service: { id: 'pantry', name: 'Food pantry' }, checkedAt,
    facts: { cost: { value: 'Free', ...cited } },
    notStated: ['delivery', 'hours', 'serviceArea', 'eligibilityNotes', 'languages', 'accessibility', 'documents', 'appointment', 'applicationUrl'],
}] });
const evidence = () => readDirectoryAssertions(pool, 'service', serviceId);

afterAll(async () => {
    for (const table of ['directory_assertions', 'directory_service_locations', 'directory_services', 'directory_places', 'directory_organizations'])
        await pool.query(`DELETE FROM ${table} WHERE strpos(id,$1)>0`, [prefix]);
    await pool.query('DELETE FROM public_resource_listings WHERE strpos(resource_uri,$1)>0', [prefix]);
    await pool.end();
});

describe('service intake persistence', () => {
    it('previews without writing, persists once and keeps earlier checks', async () => {
        await expect(importServiceIntake(pool, intake('2026-12-01T00:00:00Z'), 'persist')).rejects.toThrow('No public listing');
        await pool.query(`INSERT INTO public_resource_listings(resource_uri,source_name,source_url,source_retrieved_at,
            source_snapshot,source_expires_at,street_address,postal_code,latitude,longitude,public_access)
            VALUES($1,'Publisher','https://example.org','2026-12-01','{"name":"Pantry site"}','2027-01-01','Public address','60601',41,-87,'Public')`, [uri]);
        const before = (await pool.query('SELECT * FROM public_resource_listings WHERE resource_uri=$1', [uri])).rows;

        expect((await importServiceIntake(pool, intake('2026-12-01T00:00:00Z'))).services).toMatchObject([{ serviceId, evidence: 1, preview: true }]);
        expect(await evidence()).toEqual([]);

        expect((await importServiceIntake(pool, intake('2026-12-01T00:00:00Z'), 'persist')).services).toMatchObject([{ replayed: false }]);
        expect((await importServiceIntake(pool, intake('2026-12-01T00:00:00Z'), 'persist')).services).toMatchObject([{ inserted: 0, replayed: true }]);
        expect((await importServiceIntake(pool, intake('2026-12-20T00:00:00Z'), 'persist')).services).toMatchObject([{ inserted: 1 }]);

        expect(await evidence()).toMatchObject([
            { value: 'Free', evidence: { confirmedAt: '2026-12-01T00:00:00Z', reviewState: 'pending', excerpt: cited.excerpt } },
            { value: 'Free', evidence: { confirmedAt: '2026-12-20T00:00:00Z', reviewState: 'pending', excerpt: cited.excerpt } },
        ]);
        expect((await pool.query('SELECT * FROM public_resource_listings WHERE resource_uri=$1', [uri])).rows).toEqual(before);
        expect((await pool.query('SELECT 1 FROM resource_service_profiles WHERE resource_uri=$1', [uri])).rowCount).toBe(0);
    });
    it('writes nothing when any listing in the file is missing', async () => {
        const input = intake('2026-12-21T00:00:00Z');
        input.services.push(...intake('2026-12-21T00:00:00Z', `${prefix}/missing`).services);
        await expect(importServiceIntake(pool, input, 'persist')).rejects.toThrow('/missing');
        expect((await evidence()).some(item => item.evidence.confirmedAt === '2026-12-21T00:00:00Z')).toBe(false);
    });
});
