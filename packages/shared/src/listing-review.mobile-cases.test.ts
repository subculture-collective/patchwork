import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { directoryReviewDecisions, directoryReviewTransition, type DirectoryAssertion,
    type DirectoryReviewDecision } from './resource-directory.js';

/** Every state of a recorded fact and what refuses each decision. The Android unit tests run the same table. */
const { now, decisions, cases } = JSON.parse(readFileSync(new URL(
    '../../mobile-contracts/fixtures/listing-review-transitions.json', import.meta.url), 'utf8')) as {
    now: string;
    decisions: DirectoryReviewDecision[];
    cases: (Pick<DirectoryAssertion['evidence'], 'reviewState' | 'conflictState' | 'confirmedAt' | 'expiresAt'>
        & { refusals: (string | null)[] })[];
};

describe('service detail decisions shared with the Android app', () => {
    it('covers every decision and state', () => {
        expect(decisions).toEqual(directoryReviewDecisions);
        expect(new Set(cases.map(entry => `${entry.reviewState} ${entry.conflictState}`)).size).toBe(3 * 3);
    });

    it.each(cases)('$reviewState, conflict $conflictState, $confirmedAt to $expiresAt', ({ refusals, ...evidence }) => {
        const assertion = { evidence } as DirectoryAssertion;
        expect(decisions.map(decision => {
            const result = directoryReviewTransition(assertion, decision, new Date(now));
            return 'refusal' in result ? result.refusal : null;
        })).toEqual(refusals);
    });
});
