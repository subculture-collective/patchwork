import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import {
    currentResourceEvidence,
    evaluateServiceEligibility,
    resourceServiceProfileSchema,
    serviceScheduleStatus,
    type EligibilityAnswers,
    type ResourceEvidence,
    type ResourceServiceProfile,
} from './resource-profile.js';

// The Android app runs this same table (ServiceProfileTest.kt), so both apps give one result.
interface Case {
    name: string;
    now: string;
    service: unknown;
    answers: EligibilityAnswers;
    expected: {
        schedule: string;
        nextOpening: string | null;
        match: string;
        rules: string[];
        questions: string[];
        notCurrent: string[];
    };
}
const cases = JSON.parse(
    readFileSync(
        new URL('../../mobile-contracts/fixtures/service-details-cases.json', import.meta.url),
        'utf8',
    ),
) as Case[];

// The web app names no next opening, so it is read here from its status rule, minute by minute.
function nextOpening(service: ResourceServiceProfile, now: Date): string | null {
    if (serviceScheduleStatus(service, now, now) !== 'scheduled-closed') return null;
    let at = Math.floor(now.getTime() / 60_000) * 60_000;
    for (let minutes = 0; minutes < 31 * 24 * 60; minutes++) {
        at += 60_000;
        const status = serviceScheduleStatus(service, new Date(at), now);
        if (status === 'scheduled-open') return new Date(at).toISOString();
        if (status === 'unknown') return null;
    }
    return null;
}

const facts = [
    'delivery', 'serviceArea', 'eligibilityNotes', 'cost', 'languages',
    'accessibility', 'documents', 'appointment', 'applicationUrl', 'hours',
] as const;

describe('service details cases shared with the native apps', () => {
    it.each(cases)('$name', ({ now: instant, service: raw, answers, expected }) => {
        const service = resourceServiceProfileSchema.parse(raw);
        const now = new Date(instant);
        const match = evaluateServiceEligibility(service, answers, now);
        const current = (evidence: ResourceEvidence) => currentResourceEvidence(evidence, now);
        expect({
            schedule: serviceScheduleStatus(service, now, now),
            nextOpening: nextOpening(service, now),
            match: match.status,
            rules: match.rules.map((rule) => rule.status),
            questions: [...new Set(service.eligibility.filter((rule) => current(rule.evidence))
                .map((rule) => rule.question))],
            notCurrent: facts.filter((key) => service[key] && !current(service[key].evidence)),
        }).toEqual(expected);
    });
});
