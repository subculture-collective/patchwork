import { resourceProfileSchema, type ResourceEvidence, type ResourceProfile } from './resource-profile.js';
import { resourceDirectorySchema, type DirectoryAssertion, type ResourceDirectory } from './resource-directory.js';

const profileFields = ['delivery', 'serviceArea', 'eligibilityNotes', 'cost', 'languages', 'accessibility', 'documents', 'appointment', 'applicationUrl', 'hours'] as const;
export const legacyServiceId = (uri: string, id: string) => `legacy:${uri}:service:${id}`;

/** Additive compatibility view. Never mutates profiles, renews review, or guesses shared ownership. */
export function directoryFromLegacyProfile(options: {
    resourceUri: string; resourceName: string; profile: unknown; observedAt: string;
    sourceIdsByUrl: ReadonlyMap<string, string>;
}): ResourceDirectory {
    const profile = resourceProfileSchema.parse(options.profile);
    const prefix = `legacy:${options.resourceUri}`;
    const placeId = `${prefix}:place`;
    const organizationId = profile.organizationName ? `${prefix}:organization` : undefined;
    const assertions: DirectoryAssertion[] = [];
    function add(subjectId: string, suffix: string, field: DirectoryAssertion['field'], value: unknown, old: ResourceEvidence) {
        const sourceId = options.sourceIdsByUrl.get(old.sourceUrl);
        if (!sourceId) throw new Error('Legacy evidence URL needs an explicit source identity.');
        assertions.push({ id: `${subjectId}:${suffix}`, subjectType: 'service', subjectId, field, value,
            evidence: { sourceId, sourceName: old.sourceName, sourceUrl: old.sourceUrl,
                observedAt: options.observedAt, confirmedAt: old.confirmedAt, expiresAt: old.expiresAt,
                reviewState: old.reviewStatus === 'reviewed' ? 'reviewed' : 'pending',
                conflictState: old.reviewStatus === 'conflicting' ? 'open' : 'none', rawSha256: null },
        } as DirectoryAssertion);
    }
    const services = profile.services.map(item => {
        const serviceId = legacyServiceId(options.resourceUri, item.id);
        for (const key of profileFields) {
            const assertion = item[key];
            if (assertion) add(serviceId, key, key, assertion.value, assertion.evidence);
        }
        item.eligibility.forEach((rule, index) => add(serviceId, `eligibility:${index}`, 'eligibility', [rule], rule.evidence));
        return { id: serviceId, name: item.name, ...(organizationId ? { organizationId } : {}),
            delivery: item.delivery?.value ?? 'unknown' as const };
    });
    return resourceDirectorySchema.parse({
        version: 1,
        organizations: organizationId ? [{ id: organizationId, name: profile.organizationName }] : [],
        places: [{ id: placeId, name: options.resourceName, visibility: 'public', legacyResourceUri: options.resourceUri }],
        services,
        serviceLocations: services.filter(item => item.delivery !== 'remote').map(item => ({
            id: `${item.id}:location`, serviceId: item.id, placeId,
        })),
        assertions,
    });
}

type Fact = { value: unknown; evidence: DirectoryAssertion['evidence'] };

/** Sources that disagree while both are unexpired are marked conflicting, never settled by date. */
function acceptedFact(facts: Fact[], now: Date, compare = (value: unknown) => JSON.stringify(value)) {
    const time = now.getTime();
    const unexpired = facts.filter(({ evidence }) => Date.parse(evidence.confirmedAt!) <= time && Date.parse(evidence.expiresAt!) > time);
    const usable = unexpired.filter(({ evidence }) => evidence.conflictState !== 'open');
    const [best] = [usable, unexpired, facts].find(group => group.length)!
        .toSorted((a, b) => Date.parse(b.evidence.expiresAt!) - Date.parse(a.evidence.expiresAt!));
    const { value, evidence } = best!;
    const conflicting = evidence.conflictState === 'open' || unexpired.some(other => compare(other.value) !== compare(value));
    return { value, evidence: { sourceUrl: evidence.sourceUrl, sourceName: evidence.sourceName, confirmedAt: evidence.confirmedAt!,
        expiresAt: evidence.expiresAt!, reviewStatus: conflicting ? 'conflicting' : 'reviewed' } satisfies ResourceEvidence };
}

/**
 * The reverse view, for a listing whose provider has not published a profile. It uses only facts in
 * the reviewed state; the caller applies reviewer decisions first. Expired facts keep their dates.
 */
export function profileFromReviewedEvidence(options: {
    resourceUri: string; organizationName?: string; now: Date;
    services: { id: string; name: string; assertions: DirectoryAssertion[] }[];
}): ResourceProfile | undefined {
    const prefix = legacyServiceId(options.resourceUri, '');
    const services = options.services.filter(service => service.id.startsWith(prefix)).flatMap(service => {
        const accepted = service.assertions.filter(assertion => assertion.evidence.reviewState === 'reviewed');
        const fields = profileFields.flatMap(key => {
            const facts = accepted.filter(assertion => assertion.field === key);
            return facts.length ? [[key, acceptedFact(facts, options.now)]] : [];
        });
        const rules = new Map<string, Fact[]>();
        for (const assertion of accepted) {
            if (assertion.field !== 'eligibility') continue;
            for (const { evidence: _recorded, ...rule } of assertion.value) {
                const key = `${rule.question} ${rule.operator}`;
                rules.set(key, [...rules.get(key) ?? [], { value: rule, evidence: assertion.evidence }]);
            }
        }
        const eligibility = [...rules.values()].map(facts => {
            const { value, evidence } = acceptedFact(facts, options.now, rule => String((rule as { value: unknown }).value));
            return { ...value as object, evidence };
        });
        if (!fields.length && !eligibility.length) return [];
        return [{ id: service.id.slice(prefix.length), name: service.name, ...Object.fromEntries(fields), eligibility }];
    });
    if (!services.length) return undefined;
    return resourceProfileSchema.parse({ version: 1, services,
        ...(options.organizationName ? { organizationName: options.organizationName } : {}) });
}
