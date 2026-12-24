import { readFileSync } from 'node:fs';
import type { Pool } from 'pg';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PostgresProjectionQueryService } from './query-service.js';
import { OrganizationService } from './organization-service.js';
import { legacyServiceId, resourceProfileSchema } from '@patchwork/shared';
import { hashRefreshValue } from './db/public-resource-refresh.js';

const now = '2026-11-16T12:00:00.000Z';
const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    `../../../packages/mobile-contracts/fixtures/${name}.json`, import.meta.url), 'utf8'));
const resourceUri = 'at://did:example:mobile-fixture/app.patchwork.directory.resource/demo';
const resource = {
    uri: resourceUri, cid: 'fixture-cid', name: 'Fictional Community Kitchen', category: 'food-bank',
    service_area: 'Cook County, Illinois', verification_status: 'unverified', operational_status: 'unknown',
    contact: { url: 'https://resources.example.test/info', phone: '+1-202-555-0100' },
    open_hours: 'Call the public number for hours.', eligibility_notes: 'Fictional listing for native tests.',
    latitude: null, longitude: null, precision_km: null, distance_km: null,
    record_created_at: now, record_updated_at: now, projected_at: now, record_origin: 'sourced-public',
};
const volunteer = {
    uri: 'at://did:example:mobile-fixture/app.patchwork.volunteer.profile/demo', cid: 'fixture-cid',
    display_name: 'Fictional Volunteer', bio: 'Fictional public profile for native tests.', capabilities: ['food'],
    availability: 'scheduled', contact_preference: 'chat', skills: [], languages: ['en', 'es'],
    service_area_label: 'Cook County, Illinois', no_permanent_address: false,
    latitude: null, longitude: null, precision_km: null, record_updated_at: now, projected_at: now, record_origin: 'synthetic',
};
const organization = {
    organization_id: '11111111-1111-4111-8111-111111111111', slug: 'fixture-organization', name: 'Fictional Community Kitchen',
    description: 'Fictional public organization for native tests.', origin: 'sourced-public',
    source_url: 'https://resources.example.test/organization', source_retrieved_at: now, source_last_verified_at: now,
    non_endorsement_label: 'A public listing does not imply participation or endorsement.', created_at: now, updated_at: now,
};
const linked = { stewardship_id: '22222222-2222-4222-8222-222222222222', resource_uri: resourceUri,
    last_reconfirmed_at: now, reconfirm_due_at: '2026-12-16T12:00:00.000Z' };

/** Answers the look at moderation marks with none, so that `pool` lists only the reads of the listing. */
const unmarkedPool = (pool: Pool) => ({ query: async (sql: string, values: unknown[]) =>
    sql.includes('moderation_queue_items m ') ? { rows: [] } : pool.query(sql, values) }) as unknown as Pool;

afterEach(() => vi.useRealTimers());
describe('native public discovery fixtures', () => {
    it('binds resource provenance to the production directory presenter', async () => {
        vi.useFakeTimers({ toFake: ['Date'] }); vi.setSystemTime(now);
        const query = vi.fn().mockResolvedValueOnce({ rows: [{ rows: [resource], total: '1', projected_at: now, state: null }] })
            .mockResolvedValueOnce({ rows: [] }).mockResolvedValueOnce({ rows: [{ resource_uri: resourceUri,
                source_name: 'Fictional source', source_url: 'https://resources.example.test/info',
                source_retrieved_at: now, claimed_by_organization_id: null }] }).mockResolvedValueOnce({ rows: [] });
        const result = await new PostgresProjectionQueryService({ query } as unknown as Pool).queryDirectory(new URLSearchParams());
        expect(result).toEqual({ statusCode: 200, body: fixture('discovery-resources') });
    });
    it('binds the public point that readers measure distance from', async () => {
        vi.useFakeTimers({ toFake: ['Date'] }); vi.setSystemTime(now);
        const query = vi.fn().mockResolvedValueOnce({ rows: [{ rows: [{ ...resource, latitude: 41.9, longitude: -87.7, precision_km: 5 }],
                total: '1', projected_at: now, state: null }] })
            .mockResolvedValueOnce({ rows: [] }).mockResolvedValueOnce({ rows: [{ resource_uri: resourceUri,
                source_name: 'Fictional source', source_url: 'https://resources.example.test/info',
                source_retrieved_at: now, claimed_by_organization_id: null }] }).mockResolvedValueOnce({ rows: [] });
        const result = await new PostgresProjectionQueryService({ query } as unknown as Pool).queryDirectory(new URLSearchParams());
        expect(result).toEqual({ statusCode: 200, body: fixture('discovery-resources-nearby') });
    });
    it.each([
        ['listing-detail', '2026-11-10T00:00:00.000Z', '2027-02-08T00:00:00.000Z', '2026-11-12T12:00:00.000Z'],
        // Expired evidence keeps the address, which readers date with the last check.
        ['listing-detail-expired', '2026-05-04T00:00:00.000Z', '2026-08-02T00:00:00.000Z', null],
        // An unconfirmed address is not an eligible one; only the approximate point is left.
        ['listing-detail-no-address', '2026-05-04T00:00:00.000Z', null, null],
    ])('binds the %s fixture to the production resource presenter', async (name, retrieved, expires, confirmed) => {
        vi.useFakeTimers({ toFake: ['Date'] }); vi.setSystemTime(now);
        const uri = 'at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen';
        const sourceUrl = 'https://resources.example.test/source';
        const point = expires ? {} : { latitude: 41, longitude: -87, precision_km: 5 };
        const query = vi.fn().mockResolvedValueOnce({ rows: [{ rows: [{ ...resource, ...point, uri,
                open_hours: 'Tuesdays, 10 to 2 (fictional).', eligibility_notes: 'Bring a bag. Fictional listing for native tests.' }],
                total: '1', projected_at: now, state: null }] })
            .mockResolvedValueOnce({ rows: expires ? [{ resource_uri: uri, street_address: '100 Example Street, Example City, IL 60000',
                latitude: 41, longitude: -87, valid_until: expires, basis: 'public-source', source_url: sourceUrl }] : [] })
            .mockResolvedValueOnce({ rows: [{ resource_uri: uri, source_name: 'Fictional source', source_url: sourceUrl,
                source_retrieved_at: retrieved, claimed_by_organization_id: null, provider_confirmed_at: confirmed }] })
            .mockResolvedValue({ rows: [] });
        const result = await new PostgresProjectionQueryService(unmarkedPool({ query } as unknown as Pool)).queryResource(new URLSearchParams({ uri }));
        expect(result).toEqual({ statusCode: 200, body: fixture(name) });
    });
    const listingUri = 'at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/fictional-community-kitchen';
    const evidence = (confirmedAt = '2026-11-10T00:00:00.000Z', expiresAt = '2026-12-10T00:00:00.000Z') => ({
        sourceUrl: 'https://resources.example.test/source', sourceName: 'Fictional source', confirmedAt, expiresAt,
        reviewStatus: 'reviewed' as const });
    const listingRows = () => vi.fn().mockResolvedValueOnce({ rows: [{ rows: [{ ...resource, uri: listingUri }],
            total: '1', projected_at: now, state: null }] })
        .mockResolvedValueOnce({ rows: [] }).mockResolvedValueOnce({ rows: [] });
    const detail = async (query: ReturnType<typeof vi.fn>) => new PostgresProjectionQueryService(unmarkedPool({ query } as unknown as Pool))
        .queryResource(new URLSearchParams({ uri: listingUri }));

    it('binds the structured service details a provider published', async () => {
        vi.useFakeTimers({ toFake: ['Date'] }); vi.setSystemTime(now);
        const profile = { version: 1, organizationName: 'Fictional Community Kitchen', services: [{
            id: 'pantry', name: 'Fictional pantry',
            hours: { evidence: evidence(), value: { timezone: 'America/Chicago',
                weekly: [{ day: 1, start: 540, end: 1020 }, { day: 4, start: 1320, end: 120 }],
                exceptions: [{ date: '2026-11-23', intervals: [] }, { date: '2026-11-27', intervals: [{ start: 600, end: 720 }] }] } },
            eligibilityNotes: { value: 'Bring a fictional card.', evidence: evidence('2026-05-01T00:00:00.000Z', '2026-06-01T00:00:00.000Z') },
            cost: { value: 'Free', evidence: evidence() },
            languages: { value: ['English', 'Spanish'], evidence: evidence() },
            documents: { value: ['Fictional card'], evidence: evidence() },
            appointment: { value: 'required', evidence: evidence() },
            applicationUrl: { value: 'https://resources.example.test/apply', evidence: evidence() },
            eligibility: [
                { question: 'ageYears', operator: 'at-least', value: 18, description: 'Age 18 or older', evidence: evidence() },
                { question: 'state', operator: 'equals', value: 'IL', description: 'Lives in Illinois', evidence: evidence() },
                { question: 'veteran', operator: 'equals', value: true, description: 'Veterans only on Fridays',
                    evidence: evidence('2026-05-01T00:00:00.000Z', '2026-06-01T00:00:00.000Z') },
            ],
        }] };
        expect(resourceProfileSchema.parse(profile)).toEqual(profile);
        const query = listingRows().mockResolvedValueOnce({ rows: [{ resource_uri: listingUri, profile, revision: 1 }] });
        expect(await detail(query)).toEqual({ statusCode: 200, body: fixture('listing-detail-services') });
    });

    it('binds service details a reviewer copied from the provider website', async () => {
        vi.useFakeTimers({ toFake: ['Date'] }); vi.setSystemTime(now);
        const serviceId = legacyServiceId(listingUri, 'pantry');
        const assertion = { id: `${serviceId}:cost`, subjectType: 'service', subjectId: serviceId, field: 'cost', value: 'Free',
            evidence: { sourceId: 'fictional-source', sourceName: 'Fictional source',
                sourceUrl: 'https://resources.example.test/source', observedAt: now,
                confirmedAt: '2026-11-10T00:00:00.000Z', expiresAt: '2026-12-10T00:00:00.000Z',
                reviewState: 'reviewed', conflictState: 'none', rawSha256: null } };
        const query = listingRows().mockResolvedValueOnce({ rows: [] }).mockResolvedValueOnce({ rows: [{
            resource_uri: listingUri, service_id: serviceId, service_name: 'Fictional pantry', organization_name: null,
            id: assertion.id, payload: assertion, content_sha256: hashRefreshValue(assertion), conflict_state: 'none' }] });
        expect(await detail(query)).toEqual({ statusCode: 200, body: fixture('listing-detail-reviewed-services') });
    });

    it('binds public volunteers without a signed-in viewer', async () => {
        vi.useFakeTimers({ toFake: ['Date'] }); vi.setSystemTime(now);
        const query = vi.fn().mockResolvedValueOnce({ rows: [{ rows: [volunteer], total: '1' }] }).mockResolvedValueOnce({ rows: [] });
        expect(await new PostgresProjectionQueryService({ query } as unknown as Pool).queryVolunteers(new URLSearchParams()))
            .toEqual({ statusCode: 200, body: fixture('discovery-volunteers') });
    });
    it('binds public organization list and profile without member/private fields', async () => {
        const query = vi.fn().mockResolvedValueOnce({ rows: [organization] })
            .mockResolvedValueOnce({ rows: [organization] }).mockResolvedValueOnce({ rows: [linked] });
        const service = new OrganizationService({ query } as unknown as Pool);
        expect(await service.listPublic()).toEqual(fixture('discovery-organizations'));
        expect(await service.getPublic(organization.organization_id)).toEqual(fixture('discovery-organization-profile'));
    });

    it('binds optional server-owned organization paging while bounding SQL output', async () => {
        const query = vi.fn().mockResolvedValueOnce({ rows: [{ rows: [organization], total: '1' }] });
        const service = new OrganizationService({ query } as unknown as Pool);
        expect(await service.listPublicPage(undefined, new URLSearchParams({ page: '1', pageSize: '20', dataset: 'all' })))
            .toEqual(fixture('discovery-organizations-page'));
        expect(query).toHaveBeenCalledWith(expect.stringContaining('LIMIT $3 OFFSET $4'), [null, null, 20, 0]);
    });

    it('rejects malformed page inputs before querying the database', async () => {
        const query = vi.fn();
        const service = new OrganizationService({ query } as unknown as Pool);
        for (const params of ['page=0', 'pageSize=101', 'page=1bad', 'dataset=private']) {
            await expect(service.listPublicPage(undefined, new URLSearchParams(params))).rejects.toThrow('query is invalid');
        }
        expect(query).not.toHaveBeenCalled();
    });
});
