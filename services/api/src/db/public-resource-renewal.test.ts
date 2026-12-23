import { describe, expect, it } from 'vitest';
import snapshot from './seed-data/chicago-metro-public-resources.json' with { type: 'json' };
import { parsePublicResourceCatalog } from './public-resource-catalog.js';
import { planPublicResourceRefresh, type RefreshListing } from './public-resource-refresh.js';
import { COORDINATE_DRIFT_TOLERANCE_METERS, planEvidenceRenewal } from './public-resource-renewal.js';

const now = new Date('2026-12-06T12:00:00Z');
const original = parsePublicResourceCatalog(snapshot).resources[0]!;
const uri = `at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/${original.id}`;
const candidate = (retrievedAt = '2026-12-06') => ({ ...structuredClone(snapshot),
    sources: Object.fromEntries(Object.entries(snapshot.sources).map(([id, source]) => [id, { ...source, retrievedAt }])),
    resources: [structuredClone(snapshot.resources[0]!)],
});
const listing = (): RefreshListing => ({
    resourceUri: uri, sourceSnapshot: structuredClone(original), sourceUrl: original.source.url,
    sourceRetrievedAt: `${original.source.retrievedAt} 00:00:00+00`, recordOrigin: 'sourced-public',
    contact: { url: original.website, ...(original.phone ? { phone: original.phone } : {}) },
    claimed: false, listed: true, profileRevision: null, pendingCorrection: false,
    recordUpdatedAt: '2026-09-08 00:00:00+00', listingUpdatedAt: '2026-09-08 00:00:00+00',
});
const renewal = (input: ReturnType<typeof candidate>, live = listing()) =>
    planEvidenceRenewal(planPublicResourceRefresh(input, [live], now), [live]);

describe('source evidence renewal', () => {
    it('renews only an unchanged listing with a newer retrieval', () => {
        const result = renewal(candidate());
        expect(result.counts).toEqual({ renew: 1 });
        expect(result.renewals).toEqual([expect.objectContaining({ resourceUri: uri, sourceId: original.sourceId,
            retrievedAt: '2026-12-06', previousRetrievedAt: listing().sourceRetrievedAt })]);
    });
    it('keeps the expiry when the retrieval is not newer', () => {
        const live = { ...listing(), sourceRetrievedAt: '2026-12-06 00:00:00+00' };
        expect(renewal(candidate(), live).counts).toEqual({ renew: 0, 'not-newer': 1 });
    });
    it('keeps the expiry of changed, protected or absent listings', () => {
        const changed = candidate(); changed.resources[0]!.usualHours = 'Changed source hours';
        expect(renewal(changed).kept).toEqual([expect.objectContaining({ disposition: 'review', fields: ['usualHours'] })]);
        expect(renewal(candidate(), { ...listing(), claimed: true }).counts).toEqual({ renew: 0, review: 1 });
        const absent = candidate(); absent.resources[0]!.id = 'another-record';
        expect(renewal(absent).counts).toEqual({ renew: 0, 'new-listing-review': 1, 'missing-review': 1 });
    });
    it(`renews coordinate drift under ${COORDINATE_DRIFT_TOLERANCE_METERS} m and keeps a larger move`, () => {
        const moved = (meters: number) => {
            const input = candidate();
            input.resources[0]!.latitude += meters / (6_371_000 * Math.PI / 180);
            return input;
        };
        const small = renewal(moved(99.5));
        expect(small.counts).toEqual({ renew: 1 });
        expect(small.renewals[0]!.coordinateDriftMeters).toBeCloseTo(99.5, 2);
        expect(renewal(moved(100.5)).kept).toEqual([expect.objectContaining({ disposition: 'review', fields: ['latitude'] })]);
        const withOtherChange = moved(0.5); withOtherChange.resources[0]!.usualHours = 'Changed source hours';
        expect(renewal(withOtherChange).counts).toEqual({ renew: 0, review: 1 });
        const live = { ...listing(), sourceRetrievedAt: '2026-12-06 00:00:00+00' };
        expect(renewal(moved(0.5), live).counts).toEqual({ renew: 0, review: 1 });
    });
    it('doubts an address only when a newer read contradicts it', () => {
        const doubts = (change: (input: ReturnType<typeof candidate>) => void, live = listing()) => {
            const input = candidate();
            change(input);
            return renewal(input, live).addressDoubts;
        };
        const doubt = (value: string | null) => [{ resourceUri: uri, doubt: value }];
        expect(doubts(() => {})).toEqual([]);
        expect(doubts(input => { input.resources[0]!.usualHours = 'Changed source hours'; })).toEqual(doubt(null));
        expect(doubts(input => { input.resources[0]!.streetAddress = '99 New Street'; })).toEqual(doubt('changed-at-source'));
        expect(doubts(input => { input.resources[0]!.latitude += 0.01; })).toEqual(doubt('changed-at-source'));
        expect(doubts(input => { input.resources[0]!.id = 'another-record'; })).toEqual(doubt('absent-from-source'));
        // An older or same-day read says nothing new about the address.
        const current = { ...listing(), sourceRetrievedAt: '2026-12-06 00:00:00+00' };
        expect(doubts(input => { input.resources[0]!.streetAddress = '99 New Street'; }, current)).toEqual([]);
        expect(doubts(input => { input.resources[0]!.id = 'another-record'; }, current)).toEqual([]);
    });
    it('refuses evidence outside the 90-day window', () => {
        expect(renewal(candidate('2026-12-07')).counts).toEqual({ renew: 0, review: 1 });
        expect(renewal(candidate('2026-09-01')).counts).toEqual({ renew: 0, review: 1 });
    });
});
