import { describe, expect, it, vi } from 'vitest';
import { buildPhase3FixtureFirehoseEvents } from '@patchwork/shared';
import { InMemoryCheckpointStore } from './checkpoint.js';
import { IndexerPipeline } from './pipeline.js';
import { IndexerRuntime } from './runtime.js';
import type {
    AtCursorHandler,
    AtEventHandler,
    AtEventSource,
    EventSourceMetrics,
} from './stream/event-source.js';

class FakeEventSource implements AtEventSource {
    startedAt: number | null | undefined;
    stopped = false;
    lagMilliseconds: number | null = 0;
    handler: AtEventHandler | null = null;
    resume: (() => void) | undefined;

    async start(
        cursor: number | null,
        onEvent: AtEventHandler,
        _onControlCursor?: AtCursorHandler,
        onResume?: () => void,
    ): Promise<void> {
        this.startedAt = cursor;
        this.handler = onEvent;
        this.resume = onResume;
    }

    async emit(event: unknown): Promise<void> {
        if (!this.handler) throw new Error('Source has not started.');
        await this.handler(event);
    }

    async stop(): Promise<void> {
        this.stopped = true;
    }

    getMetrics(): EventSourceMetrics {
        return {
            connected: !this.stopped,
            connectionsTotal: 1,
            reconnectsTotal: 0,
            malformedFramesTotal: 0,
            oversizedFramesTotal: 0,
            duplicateFramesTotal: 0,
            outOfOrderFramesTotal: 0,
            lagMilliseconds: this.lagMilliseconds,
            lastAcknowledgedCursor: this.startedAt ?? null,
        };
    }
}

describe('IndexerRuntime', () => {
    it('accepts earlier events again when the source resumes after a failed write', async () => {
        const checkpointStore = new InMemoryCheckpointStore();
        await checkpointStore.save(40);
        let failing = false;
        const applied: number[] = [];
        const pipeline = new IndexerPipeline({
            checkpointStore,
            projectionStore: {
                apply: async event => {
                    if (failing) throw new Error('DB unavailable');
                    applied.push(event.seq);
                },
            },
        });
        const source = new FakeEventSource();
        const runtime = new IndexerRuntime({ pipeline, source });
        const raw = buildPhase3FixtureFirehoseEvents()[0] as Record<string, unknown>;
        await runtime.start();
        await source.emit({ ...raw, seq: 41 });
        failing = true;
        await expect(source.emit({ ...raw, seq: 42 })).rejects.toThrow('DB unavailable');
        failing = false;
        // Without a new connection nothing may overtake the failed event.
        await expect(source.emit({ ...raw, seq: 41 })).rejects.toThrow('pending');

        source.resume!();
        await source.emit({ ...raw, seq: 41 });
        await source.emit({ ...raw, seq: 42 });
        expect(applied).toEqual([41, 41, 42]);
        await runtime.stop();
        expect((await checkpointStore.load())!.cursor).toBe(42);
    });

    it.each(['projection', 'lifecycle', 'quarantine'])(
        'restarts before a failed %s write and suppresses freshness until recovery',
        async stage => {
            const checkpointStore = new InMemoryCheckpointStore();
            await checkpointStore.save(40);
            let failing = false;
            const write = async (name: string) => {
                if (failing && stage === name) throw new Error(stage);
            };
            const options = {
                checkpointStore,
                projectionStore: { apply: () => write('projection') },
                lifecycleReconciler: { reconcile: () => write('lifecycle') },
                deadLetterStore: { append: () => write('quarantine') },
            };
            const pipeline = new IndexerPipeline(options);
            const source = new FakeEventSource();
            const heartbeat = vi.fn(async () => {});
            const runtime = new IndexerRuntime({ pipeline, source, heartbeat, heartbeatIntervalMs: 10 });
            const raw = buildPhase3FixtureFirehoseEvents()[0] as Record<string, unknown>;
            const event = stage === 'quarantine' ? { seq: 42 } : { ...raw, seq: 42 };
            vi.useFakeTimers();
            try {
                await runtime.start();
                await source.emit({ ...raw, seq: 41 });
                failing = true;
                await expect(source.emit(event)).rejects.toThrow(stage);
                await expect(pipeline.acknowledgeControlCursor(43)).rejects.toThrow();
                await expect(source.emit({ ...raw, seq: 44 })).rejects.toThrow();
                await vi.advanceTimersByTimeAsync(30);
                expect(heartbeat).toHaveBeenCalledTimes(2);
            } finally {
                vi.useRealTimers();
                await runtime.stop();
            }
            failing = false;
            const restarted = new FakeEventSource();
            const next = new IndexerRuntime({ pipeline: new IndexerPipeline(options), source: restarted });
            await next.start();
            expect(restarted.startedAt).toBe(41);
            await restarted.emit(event);
            await next.stop();
            expect((await checkpointStore.load())?.cursor).toBe(42);
        },
    );

    it('resumes the source and checkpoints accepted events during shutdown', async () => {
        const checkpointStore = new InMemoryCheckpointStore();
        await checkpointStore.save(41);
        const pipeline = new IndexerPipeline({
            checkpointStore,
            checkpointInterval: 100,
        });
        const source = new FakeEventSource();
        const runtime = new IndexerRuntime({ pipeline, source });

        await runtime.start();
        expect(source.startedAt).toBe(41);

        const event = {
            ...(buildPhase3FixtureFirehoseEvents()[0] as Record<string, unknown>),
            seq: 42,
        };
        await source.emit(event);
        await runtime.stop();

        expect(source.stopped).toBe(true);
        expect((await checkpointStore.load())?.cursor).toBe(42);
    });

    it('records durable heartbeats at startup and after accepted events', async () => {
        const checkpointStore = new InMemoryCheckpointStore();
        await checkpointStore.save(50);
        const pipeline = new IndexerPipeline({
            checkpointStore,
            checkpointInterval: 100,
        });
        const source = new FakeEventSource();
        const heartbeats: Array<number | null> = [];
        const runtime = new IndexerRuntime({
            pipeline,
            source,
            heartbeat: async cursor => {
                heartbeats.push(cursor);
            },
            heartbeatIntervalMs: 60_000,
        });

        await runtime.start();
        await source.emit({
            ...(buildPhase3FixtureFirehoseEvents()[0] as Record<string, unknown>),
            seq: 51,
        });
        await runtime.stop();

        expect(heartbeats).toEqual([50, 51]);
    });
    it('does not renew freshness while replaying old events or before a source observation', async () => {
        const pipeline = new IndexerPipeline({ checkpointStore: new InMemoryCheckpointStore() });
        const source = new FakeEventSource();
        source.lagMilliseconds = null;
        const heartbeats: Array<number | null> = [];
        const runtime = new IndexerRuntime({ pipeline, source, heartbeat: async cursor => { heartbeats.push(cursor); } });
        await runtime.start();
        source.lagMilliseconds = 60_000;
        await source.emit({ ...(buildPhase3FixtureFirehoseEvents()[0] as Record<string, unknown>), seq: 51 });
        expect(heartbeats).toEqual([]);
        source.lagMilliseconds = 0;
        await source.emit({ ...(buildPhase3FixtureFirehoseEvents()[0] as Record<string, unknown>), seq: 52 });
        expect(heartbeats).toEqual([52]);
        await runtime.stop();
    });

});
