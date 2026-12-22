import { describe, expect, it } from 'vitest';
import { currentDirectoryAssertion, directoryAssertionsFor, directoryReviewTransition, effectiveDirectoryAssertion,
    resourceDirectorySchema, type DirectoryAssertion } from './resource-directory.js';
import { directoryFromLegacyProfile, legacyServiceId, profileFromReviewedEvidence } from './resource-directory-legacy.js';

const evidence = { sourceId: 'publisher-one', sourceName: 'Official publisher', sourceUrl: 'https://example.org/service',
    observedAt: '2026-09-20T00:00:00Z', confirmedAt: '2026-09-01T00:00:00Z', expiresAt: '2026-10-01T00:00:00Z',
    reviewState: 'reviewed' as const, conflictState: 'none' as const, rawSha256: null };
const now = new Date('2026-09-20T00:00:00Z');
const hours = { timezone: 'America/Chicago', weekly: [{ day: 1, start: 540, end: 1020 }], exceptions: [] };
const graph = () => resourceDirectorySchema.parse({ version: 1,
    organizations: [{ id: 'org', name: 'Community aid' }],
    places: [{ id: 'site-a', name: 'Site A', visibility: 'public' }, { id: 'site-b', name: 'Site B', visibility: 'public' }],
    services: [{ id: 'food', name: 'Food support', organizationId: 'org', delivery: 'in-person' },
        { id: 'advice', name: 'Advice', organizationId: 'org', delivery: 'hybrid' }],
    serviceLocations: [{ id: 'food-a', serviceId: 'food', placeId: 'site-a' },
        { id: 'food-b', serviceId: 'food', placeId: 'site-b' }, { id: 'advice-a', serviceId: 'advice', placeId: 'site-a' }],
    assertions: [{ id: 'building-hours', subjectType: 'place', subjectId: 'site-a', field: 'hours', value: hours, evidence }],
});

describe('organization/place/service evidence graph', () => {
    it('supports multiple services per site and sites per service without inheriting building hours', () => {
        const value = graph();
        expect(value.services).toHaveLength(2);
        expect(value.serviceLocations).toHaveLength(3);
        expect(directoryAssertionsFor(value, 'place', 'site-a', 'hours', now)).toHaveLength(1);
        expect(directoryAssertionsFor(value, 'service', 'food', 'hours', now)).toEqual([]);
        expect(directoryAssertionsFor(value, 'service-location', 'food-a', 'hours', now)).toEqual([]);
    });
    it('rejects dangling references and duplicate relationships', () => {
        const value = graph();
        expect(() => resourceDirectorySchema.parse({ ...value, organizations: [] })).toThrow('organization');
        expect(() => resourceDirectorySchema.parse({ ...value, places: [] })).toThrow('endpoint');
        expect(() => resourceDirectorySchema.parse({ ...value, serviceLocations: [...value.serviceLocations,
            { ...value.serviceLocations[0], id: 'another-id' }] })).toThrow('Duplicate');
        expect(() => resourceDirectorySchema.parse({ ...value, assertions: [{ ...value.assertions[0], subjectId: 'missing' }] })).toThrow('subject');
    });
    it('supports remote and confidential services without exposing an address or public listing link', () => {
        expect(resourceDirectorySchema.parse({ version: 1, organizations: [],
            places: [{ id: 'shelter', name: 'Confidential shelter', visibility: 'confidential' }],
            services: [{ id: 'phone', name: 'Telephone support', delivery: 'remote' }],
            serviceLocations: [], assertions: [] }).services[0]!.delivery).toBe('remote');
        const value = graph();
        expect(() => resourceDirectorySchema.parse({ ...value, services: value.services.map(item => ({ ...item, delivery: 'remote' })) })).toThrow('Remote');
        expect(() => resourceDirectorySchema.parse({ ...value, places: [{ ...value.places[0], visibility: 'confidential',
            legacyResourceUri: 'at://public/resource/site' }] })).toThrow('Confidential');
        expect(() => resourceDirectorySchema.parse({ ...value, places: [{ ...value.places[0], streetAddress: 'Private location' }] })).toThrow();
    });
    it('keeps competing assertions and fails closed on open conflicts, expiry, pending review and future confirmation', () => {
        const value = graph();
        const first = value.assertions[0]!;
        value.assertions.push({ ...first, id: 'other-hours', evidence: { ...evidence, sourceId: 'publisher-two' } });
        expect(directoryAssertionsFor(value, 'place', 'site-a', 'hours', now)).toHaveLength(2);
        for (const change of [{ conflictState: 'open' as const }, { reviewState: 'pending' as const },
            { expiresAt: now.toISOString() }, { confirmedAt: '2026-09-21T00:00:00Z' }]) {
            expect(currentDirectoryAssertion({ ...first, evidence: { ...evidence, ...change } }, now)).toBe(false);
        }
        expect(() => resourceDirectorySchema.parse({ ...value, assertions: [{ ...first,
            evidence: { ...evidence, confirmedAt: null } }] })).toThrow('confirmation');
    });
    it('never treats a later observation as renewed confirmation', () => {
        const assertion = graph().assertions[0]!;
        assertion.evidence.observedAt = '2026-11-01T00:00:00Z';
        expect(currentDirectoryAssertion(assertion, new Date('2026-11-01T00:00:00Z'))).toBe(false);
    });
});

describe('legacy profile compatibility view', () => {
    const oldEvidence = { sourceUrl: evidence.sourceUrl, sourceName: evidence.sourceName,
        confirmedAt: evidence.confirmedAt, expiresAt: evidence.expiresAt, reviewStatus: 'reviewed' };
    const options = () => ({ resourceUri: 'at://did:example:publisher/app.patchwork.directory.resource/site',
        resourceName: 'Community center', observedAt: '2026-11-01T00:00:00Z',
        sourceIdsByUrl: new Map([[evidence.sourceUrl, evidence.sourceId]]),
        profile: { version: 1, organizationName: 'Community aid', services: [
            { id: 'food', name: 'Meals', hours: { value: hours, evidence: oldEvidence } },
            { id: 'phone', name: 'Telephone advice', delivery: { value: 'remote', evidence: oldEvidence } },
        ] },
    });
    it('preserves evidence dates, leaves legacy inputs intact, and does not invent a hash or remote location', () => {
        const input = options();
        const before = JSON.stringify(input.profile);
        const value = directoryFromLegacyProfile(input);
        expect(JSON.stringify(input.profile)).toBe(before);
        expect(value.serviceLocations).toHaveLength(1);
        expect(value.assertions[0]!.evidence).toMatchObject({ confirmedAt: oldEvidence.confirmedAt,
            expiresAt: oldEvidence.expiresAt, rawSha256: null });
        expect(currentDirectoryAssertion(value.assertions[0]!, new Date(input.observedAt))).toBe(false);
        expect(directoryFromLegacyProfile(input)).toEqual(value);
    });
    it('requires explicit source identity and keeps similarly named legacy organizations separate', () => {
        const input = options();
        expect(() => directoryFromLegacyProfile({ ...input, sourceIdsByUrl: new Map() })).toThrow('source identity');
        const first = directoryFromLegacyProfile(input);
        const second = directoryFromLegacyProfile({ ...input, resourceUri: `${input.resourceUri}-other` });
        expect(first.organizations[0]!.id).not.toBe(second.organizations[0]!.id);
    });
});

describe('listing details from reviewed evidence', () => {
    const resourceUri = 'at://did:example:publisher/app.patchwork.directory.resource/site';
    const serviceId = legacyServiceId(resourceUri, 'food');
    const fact = (value: string, patch: Partial<DirectoryAssertion['evidence']> = {}) => ({
        id: `${value}:${JSON.stringify(patch)}`, subjectType: 'service', subjectId: serviceId, field: 'cost', value,
        evidence: { ...evidence, reviewState: 'reviewed', conflictState: 'none', ...patch } }) as DirectoryAssertion;
    const profile = (assertions: DirectoryAssertion[], at = now) => profileFromReviewedEvidence({
        resourceUri, organizationName: 'Community aid', now: at, services: [{ id: serviceId, name: 'Meals', assertions }] });
    const cost = (assertions: DirectoryAssertion[], at = now) => profile(assertions, at)?.services[0]?.cost;
    const later = { confirmedAt: '2026-09-10T00:00:00Z', expiresAt: '2026-10-10T00:00:00Z' };

    it('uses only accepted facts and keeps the source dates', () => {
        expect(profile([fact('Free', { reviewState: 'pending' }), fact('$5', { reviewState: 'rejected' })])).toBeUndefined();
        expect(profile([fact('Free')])).toMatchObject({ organizationName: 'Community aid', services: [{ id: 'food', name: 'Meals',
            cost: { value: 'Free', evidence: { sourceUrl: evidence.sourceUrl, confirmedAt: evidence.confirmedAt,
                expiresAt: evidence.expiresAt, reviewStatus: 'reviewed' } } }] });
        expect(cost([fact('Free')], new Date('2027-01-01T00:00:00Z'))!.evidence.expiresAt).toBe(evidence.expiresAt);
        expect(profileFromReviewedEvidence({ resourceUri, now, services: [{ id: 'elsewhere', name: 'Other', assertions: [fact('Free')] }] })).toBeUndefined();
    });
    it('prefers the later of equal checks and marks sources that disagree', () => {
        expect(cost([fact('Free'), fact('Free', later)])!.evidence).toMatchObject({ expiresAt: later.expiresAt, reviewStatus: 'reviewed' });
        expect(cost([fact('Free'), fact('$5', later)])!.evidence.reviewStatus).toBe('conflicting');
        expect(cost([fact('Free', { conflictState: 'open' })])!.evidence.reviewStatus).toBe('conflicting');
        // An expired check no longer disagrees with a current one.
        expect(cost([fact('$5', { confirmedAt: '2026-08-01T00:00:00Z', expiresAt: '2026-08-31T00:00:00Z' }), fact('Free')]))
            .toMatchObject({ value: 'Free', evidence: { reviewStatus: 'reviewed' } });
    });
    it('gives eligibility rules the reviewed dates, once per question', () => {
        const rule = (value: number, patch = {}) => ({ ...fact(String(value), patch), field: 'eligibility', value: [{
            question: 'ageYears', operator: 'at-least', value, description: `Ages ${value} and over`,
            evidence: { sourceUrl: evidence.sourceUrl, sourceName: 'Recorded', confirmedAt: evidence.confirmedAt,
                expiresAt: evidence.expiresAt, reviewStatus: 'pending' } }] }) as DirectoryAssertion;
        expect(profile([rule(18), rule(18, later)])!.services[0]!.eligibility).toMatchObject([
            { value: 18, evidence: { expiresAt: later.expiresAt, reviewStatus: 'reviewed' } }]);
        expect(profile([rule(18), rule(21, later)])!.services[0]!.eligibility).toMatchObject([{ evidence: { reviewStatus: 'conflicting' } }]);
    });
});

describe('reviewer decisions on assertions', () => {
    const pending = (patch: Partial<DirectoryAssertion['evidence']> = {}): DirectoryAssertion => ({
        id: 'cost', subjectType: 'service', subjectId: 'food', field: 'cost', value: 'Free',
        evidence: { ...evidence, reviewState: 'pending', ...patch },
    });
    const review = (reviewState: 'pending' | 'reviewed' | 'rejected', conflictState: 'none' | 'open' | 'resolved') => ({
        revision: 1, decision: 'accept' as const, reviewState, conflictState,
        reviewerDid: 'did:example:reviewer', reason: 'Checked the publisher page.', decidedAt: now.toISOString(),
    });
    it('accepts only with the source confirmation current, never renewing its dates', () => {
        expect(directoryReviewTransition(pending(), 'accept', now)).toEqual({ reviewState: 'reviewed', conflictState: 'none' });
        expect(directoryReviewTransition(pending({ confirmedAt: null, expiresAt: null }), 'accept', now))
            .toEqual({ refusal: 'confirmation-missing' });
        expect(directoryReviewTransition(pending(), 'accept', new Date('2026-10-01T00:00:00Z'))).toEqual({ refusal: 'not-current' });
        expect(directoryReviewTransition(pending(), 'accept', new Date('2026-08-31T00:00:00Z'))).toEqual({ refusal: 'not-current' });
        expect(directoryReviewTransition(pending({ conflictState: 'open' }), 'accept', now)).toEqual({ refusal: 'conflict-open' });
        expect(directoryReviewTransition(pending({ reviewState: 'reviewed' }), 'accept', now)).toEqual({ refusal: 'unchanged' });
    });
    it('rejects, flags and resolves conflicts without touching the other state', () => {
        expect(directoryReviewTransition(pending({ conflictState: 'open' }), 'reject', now)).toEqual({ reviewState: 'rejected', conflictState: 'open' });
        expect(directoryReviewTransition(pending({ reviewState: 'rejected' }), 'reject', now)).toEqual({ refusal: 'unchanged' });
        expect(directoryReviewTransition(pending({ reviewState: 'reviewed' }), 'flag-conflict', now)).toEqual({ reviewState: 'reviewed', conflictState: 'open' });
        expect(directoryReviewTransition(pending({ conflictState: 'open' }), 'flag-conflict', now)).toEqual({ refusal: 'unchanged' });
        expect(directoryReviewTransition(pending({ conflictState: 'open' }), 'resolve-conflict', now)).toEqual({ reviewState: 'pending', conflictState: 'resolved' });
        expect(directoryReviewTransition(pending({ conflictState: 'resolved' }), 'resolve-conflict', now)).toEqual({ refusal: 'no-open-conflict' });
    });
    it('qualifies evidence by the latest decision while keeping the original assertion', () => {
        const original = pending({ conflictState: 'open' });
        expect(currentDirectoryAssertion(original, now)).toBe(false);
        const accepted = effectiveDirectoryAssertion(original, review('reviewed', 'resolved'));
        expect(currentDirectoryAssertion(accepted, now)).toBe(true);
        expect(accepted.evidence).toMatchObject({ confirmedAt: evidence.confirmedAt, expiresAt: evidence.expiresAt });
        expect(original.evidence).toMatchObject({ reviewState: 'pending', conflictState: 'open' });
        expect(currentDirectoryAssertion(effectiveDirectoryAssertion(original, review('rejected', 'resolved')), now)).toBe(false);
        expect(effectiveDirectoryAssertion(original, null)).toBe(original);
    });
});
