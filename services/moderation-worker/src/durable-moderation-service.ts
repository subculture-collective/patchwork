import {
    type ApplyModerationPolicyActionInput,
    type EnqueueModerationReviewInput,
    type ModerationAuditRecord,
    type ModerationQueueItem,
} from '@patchwork/shared';
import type { PostgresModerationAuditStore } from './postgres-audit-store.js';
import type { PostgresModerationQueueStore } from './postgres-queue-store.js';

export class DurableModerationWorkerService {
    constructor(
        private readonly queue: PostgresModerationQueueStore,
        private readonly audit: PostgresModerationAuditStore,
    ) {}

    async enqueue(
        input: EnqueueModerationReviewInput & { reportId: string },
    ): Promise<ModerationQueueItem> {
        return this.queue.recordReport(input);
    }

    async applyPolicy(
        input: ApplyModerationPolicyActionInput & {
            occurredAt: string;
            idempotencyKey: string;
            expectedUpdatedAt?: string;
        },
    ): Promise<ModerationQueueItem> {
        const outcome = await this.audit.applyPolicyAction({
            subjectUri: input.subjectUri,
            actorDid: input.actorDid,
            action: input.action,
            reason: input.reason,
            occurredAt: input.occurredAt,
            idempotencyKey: input.idempotencyKey,
            expectedUpdatedAt: input.expectedUpdatedAt,
        });
        return outcome.item;
    }

    getState(subjectUri: string): Promise<ModerationQueueItem | null> {
        return this.queue.get(subjectUri);
    }

    listQueue(): Promise<ModerationQueueItem[]> {
        return this.queue.list();
    }

    listAudit(subjectUri: string): Promise<ModerationAuditRecord[]> {
        return this.audit.getAuditTrail(subjectUri);
    }
}
