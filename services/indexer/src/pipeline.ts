import { isDeepStrictEqual } from 'node:util';
import {
    DiscoveryIndexStore,
    FirehoseConsumer,
    buildPhase3FixtureFirehoseEvents,
    type AidQueryInput,
    type CheckpointStore,
    type DirectoryQueryInput,
    type IngestionFailure,
    type NormalizedFirehoseEvent,
} from '@patchwork/shared';
import { InMemoryCheckpointStore } from './checkpoint.js';
import { MetricsCollector, type IngestionRuntimeMetrics } from './metrics.js';

export interface IndexerPipelineIngestResult {
    normalizedCount: number;
    normalizedEvents: NormalizedFirehoseEvent[];
    failureCount: number;
    quarantinedCount: number;
    checkpointSeq: number;
    metrics: ReturnType<FirehoseConsumer['getMetrics']>;
    failures: ReturnType<FirehoseConsumer['ingest']>['failures'];
}

export interface IndexerPipelineOptions {
    /**
     * Checkpoint store for persisting firehose cursor position.
     * Defaults to InMemoryCheckpointStore if not provided.
     */
    checkpointStore?: CheckpointStore;

    /**
     * How often to save checkpoints (in number of processed events).
     * Defaults to 100. Set to 1 for tests to checkpoint after every batch.
     */
    checkpointInterval?: number;

    projectionStore?: {
        apply(event: NormalizedFirehoseEvent): Promise<void>;
    };

    deadLetterStore?: {
        append(failure: IngestionFailure): Promise<void>;
    };

    lifecycleReconciler?: {
        reconcile(event: NormalizedFirehoseEvent): Promise<void>;
    };
}

export class IndexerPipeline {
    private consumer = new FirehoseConsumer();
    private store = new DiscoveryIndexStore();
    private readonly checkpointStore: CheckpointStore;
    private readonly checkpointInterval: number;
    private readonly metricsCollector = new MetricsCollector();
    private readonly projectionStore?: IndexerPipelineOptions['projectionStore'];
    private readonly deadLetterStore?: IndexerPipelineOptions['deadLetterStore'];
    private readonly lifecycleReconciler?: IndexerPipelineOptions['lifecycleReconciler'];
    private eventsSinceCheckpoint = 0;
    private appliedSeq = -1;
    private pendingBatch?: readonly unknown[];
    private applying = false;

    hasPendingBatch(): boolean {
        return this.pendingBatch !== undefined;
    }

    /**
     * Forget a batch that failed to apply. Only safe when the source is about
     * to deliver again everything after the last acknowledged position.
     */
    discardPendingBatch(): void {
        this.pendingBatch = undefined;
    }

    constructor(options?: IndexerPipelineOptions) {
        this.checkpointStore =
            options?.checkpointStore ?? new InMemoryCheckpointStore();
        this.checkpointInterval = options?.checkpointInterval ?? 100;
        this.projectionStore = options?.projectionStore;
        this.deadLetterStore = options?.deadLetterStore;
        this.lifecycleReconciler = options?.lifecycleReconciler;
    }

    /**
     * Load the last checkpoint and return the cursor to resume from.
     * Returns null if no checkpoint exists (start from the beginning).
     */
    async loadCheckpoint(): Promise<number | null> {
        const checkpoint = await this.checkpointStore.load();
        this.appliedSeq = Math.max(this.appliedSeq, checkpoint?.cursor ?? -1);
        return checkpoint?.cursor ?? null;
    }

    ingest(rawEvents: readonly unknown[]): IndexerPipelineIngestResult {
        const ingested = this.consumer.ingest(rawEvents);
        this.store.applyEvents(ingested.normalizedEvents);

        this.metricsCollector.recordEvents(ingested.normalizedEvents.length);
        this.metricsCollector.recordErrors(ingested.failures.length);
        return {
            normalizedCount: ingested.normalizedEvents.length,
            normalizedEvents: ingested.normalizedEvents,
            failureCount: ingested.failures.length,
            quarantinedCount: 0,
            checkpointSeq: ingested.checkpointSeq,
            metrics: ingested.metrics,
            failures: ingested.failures,
        };
    }

    /**
     * Ingest a batch and persist a checkpoint if the interval threshold is met.
     * This is the primary method for production ingestion loops.
     */
    async ingestAndCheckpoint(
        rawEvents: readonly unknown[],
    ): Promise<IndexerPipelineIngestResult> {
        // Source cursors can be sparse. Only redelivery of the unresolved
        // batch can close a gap, never a higher cursor.
        if (this.applying || (this.pendingBatch && !isDeepStrictEqual(this.pendingBatch, rawEvents))) {
            throw new Error('An earlier indexer batch is still pending.');
        }
        this.pendingBatch = rawEvents;
        this.applying = true;
        try {
            return await this.applyBatch(rawEvents);
        } finally {
            this.applying = false;
        }
    }

    private async applyBatch(rawEvents: readonly unknown[]): Promise<IndexerPipelineIngestResult> {
        const result = this.ingest(rawEvents);

        for (const event of result.normalizedEvents) {
            await this.projectionStore?.apply(event);
            await this.lifecycleReconciler?.reconcile(event);
        }
        if (this.deadLetterStore) {
            for (const failure of result.failures) {
                await this.deadLetterStore.append(failure);
            }
            result.quarantinedCount = result.failures.length;
        }

        const persistedCount =
            result.normalizedCount + result.quarantinedCount;
        if (persistedCount !== rawEvents.length) {
            throw new Error('Rejected events require durable quarantine.');
        }
        for (const event of rawEvents) {
            if (typeof event === 'object' && event !== null && 'seq' in event &&
                typeof event.seq === 'number' && Number.isSafeInteger(event.seq)) {
                this.appliedSeq = Math.max(this.appliedSeq, event.seq);
            }
        }
        this.pendingBatch = undefined;
        result.checkpointSeq = this.appliedSeq;
        this.eventsSinceCheckpoint += persistedCount;
        if (this.eventsSinceCheckpoint >= this.checkpointInterval) {
            await this.saveCheckpoint();
        }

        return result;
    }

    /**
     * Force a checkpoint save regardless of the interval.
     */
    async saveCheckpoint(): Promise<void> {
        const seq = this.appliedSeq;
        if (seq >= 0) {
            await this.checkpointStore.save(seq);
            this.eventsSinceCheckpoint = 0;
        }
    }

    /** Persist a successfully handled non-record event (account, identity, sync). */
    async acknowledgeControlCursor(seq: number): Promise<void> {
        if (!Number.isSafeInteger(seq) || seq < 0) {
            throw new Error('Control-event cursor must be a non-negative integer.');
        }
        if (this.hasPendingBatch()) {
            throw new Error('Cannot acknowledge control cursor while a batch is pending.');
        }
        this.appliedSeq = Math.max(this.appliedSeq, seq);
        await this.checkpointStore.save(this.appliedSeq);
        this.eventsSinceCheckpoint = 0;
    }

    replay(rawEvents: readonly unknown[]): IndexerPipelineIngestResult {
        this.consumer = new FirehoseConsumer();
        this.store = new DiscoveryIndexStore();

        return this.ingest(rawEvents);
    }

    /**
     * Replay events from a specific cursor position.
     * Filters rawEvents to only those with seq > cursor.
     */
    replayFromCursor(
        rawEvents: readonly unknown[],
        cursor: number,
    ): IndexerPipelineIngestResult {
        const filtered = rawEvents.filter((event: unknown) => {
            if (
                typeof event === 'object' &&
                event !== null &&
                'seq' in event &&
                typeof (event as Record<string, unknown>).seq === 'number'
            ) {
                return (event as Record<string, unknown>).seq as number > cursor;
            }
            return true;
        });

        return this.ingest(filtered);
    }

    queryMap(input: AidQueryInput) {
        return this.store.queryMap(input);
    }

    queryFeed(input: AidQueryInput) {
        return this.store.queryFeed(input);
    }

    queryDirectory(input: DirectoryQueryInput) {
        return this.store.queryDirectory(input);
    }

    getStats() {
        return this.store.getStats();
    }

    getMetrics() {
        return this.consumer.getMetrics();
    }

    getCheckpointSeq() {
        return this.appliedSeq;
    }

    getLogs() {
        return this.consumer.getLogs();
    }

    getCheckpointStore(): CheckpointStore {
        return this.checkpointStore;
    }

    /**
     * Get a full runtime metrics snapshot including checkpoint health.
     */
    async getRuntimeMetrics(): Promise<IngestionRuntimeMetrics> {
        const checkpointHealth = await this.checkpointStore.health();
        return this.metricsCollector.snapshot(checkpointHealth);
    }
}

export const createFixtureIndexerPipeline = (): IndexerPipeline => {
    const pipeline = new IndexerPipeline();
    pipeline.ingest(buildPhase3FixtureFirehoseEvents());
    return pipeline;
};
