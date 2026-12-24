import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { applyModerationTransition, type ModerationPolicyAction, type ModerationQueueItem } from './moderation.js';

/** Every state a case can be in, and where each action leads. The Android unit tests run the same table. */
const { actions, cases } = JSON.parse(readFileSync(new URL(
    '../../mobile-contracts/fixtures/moderation-transitions.json', import.meta.url), 'utf8')) as {
    actions: ModerationPolicyAction[];
    cases: {
        state: [ModerationQueueItem['queueStatus'], ModerationQueueItem['visibility'], ModerationQueueItem['appealState']];
        needsTriage: boolean;
        next: ([string, string, string] | null)[];
    }[];
};

describe('moderation transition cases shared with the Android app', () => {
    it('covers every state', () => {
        expect(new Set(cases.map(entry => JSON.stringify([entry.state, entry.needsTriage]))).size).toBe(2 * 3 * 5 * 2);
    });

    it.each(cases)('$state new evidence: $needsTriage', ({ state, needsTriage, next }) => {
        const [queueStatus, visibility, appealState] = state;
        const item = { subjectUri: 'at://did:example:a/b/c', queueStatus, visibility, appealState, needsTriage } as ModerationQueueItem;
        expect(actions.map(action => {
            try {
                const result = applyModerationTransition(item, action);
                return [result.queueStatus, result.visibility, result.appealState];
            } catch {
                return null;
            }
        })).toEqual(next);
    });
});
