import { setTimeout as delay } from 'node:timers/promises';
import {
    Jetstream,
    websocketTransport,
    type CollectionFilter,
    type JetstreamOpts,
    type TypedEvent,
} from '@bsky/jetstream';
import type {
    AtCursorHandler,
    AtEventHandler,
    AtEventSource,
    EventSourceMetrics,
} from './event-source.js';

interface JetstreamCommitEvent {
    did: string;
    seq: number;
    time: string;
    kind: 'commit';
    commit: {
        operation: 'create' | 'update' | 'delete';
        collection: string;
        rkey: string;
        rev: string;
        cid?: unknown;
        record?: unknown;
    };
}

interface JetstreamV2ControlHandlers {
    identity(event: Extract<TypedEvent, { kind: 'identity' }>): Promise<void>;
    account(event: Extract<TypedEvent, { kind: 'account' }>): Promise<void>;
    sync(event: Extract<TypedEvent, { kind: 'sync' }>): Promise<void>;
}

interface JetstreamV2EventSourceOptions {
    service: string;
    apiKey: string;
    collections: readonly string[];
    relevantDids?: readonly string[];
    controls: JetstreamV2ControlHandlers;
    /**
     * Drop the connection and resume from the last acknowledged position when
     * no event arrives for this long. The stream carries network-wide account
     * and identity events, so a healthy connection is never quiet for minutes.
     */
    idleTimeoutMs?: number;
    /**
     * Called instead of connecting when the last acknowledged position is
     * missing or too old for the live stream. Only an archive rebuild can
     * close that gap.
     */
    onPositionExpired: () => void;
    createClient?: (options: JetstreamOpts) => Pick<Jetstream, 'live'>;
}

const DEFAULT_IDLE_TIMEOUT_MS = 120_000;

// Servers behind the same address can be a little ahead of or behind each
// other, so every connection starts this far before the saved position.
const RESUME_OVERLAP_US = 60_000_000;

// The live stream reaches back 36 hours and skips ahead when asked for more.
const RESUME_WINDOW_MS = 35 * 60 * 60 * 1_000;

/**
 * Position of an event as the Unix microseconds at which Jetstream saw it.
 *
 * An event's own `seq` is numbered by the server that sent it. Servers behind
 * the same address number differently, so a saved `seq` can mean a moment days
 * away on the next connection. The time means the same on all of them.
 */
export const eventCursor = (time: string): number => {
    const milliseconds = Date.parse(time);
    if (Number.isNaN(milliseconds)) {
        throw new Error('Jetstream v2 event has no valid time.');
    }
    const microseconds = /\.\d{3}(\d{3})/.exec(time)?.[1] ?? '0';
    return milliseconds * 1_000 + Number(microseconds);
};

/** The event with its server-specific `seq` replaced by its portable position. */
export const withEventCursor = <T extends { seq: number; time: string }>(
    event: T,
): T => ({ ...event, seq: eventCursor(event.time) });

export const canResumeFrom = (cursor: number | null): cursor is number =>
    cursor !== null && cursor / 1_000 > Date.now() - RESUME_WINDOW_MS;

// Do not log messages, request URLs, headers, or response bodies.
const errorMetadata = (error: unknown): { name: string; code?: string } => {
    const metadata: { name: string; code?: string } = {
        name: error instanceof Error ? error.name : 'UnknownError',
    };
    if (
        typeof error === 'object' &&
        error !== null &&
        'code' in error &&
        typeof error.code === 'string'
    ) {
        metadata.code = error.code;
    }
    return metadata;
};

export const sdkServiceUrl = (service: string): string => {
    const url = new URL(service);
    if (url.protocol === 'wss:') url.protocol = 'https:';
    if (url.protocol === 'ws:') url.protocol = 'http:';
    url.pathname = '';
    url.search = '';
    url.hash = '';
    return url.toString();
};

const initialMetrics = (): EventSourceMetrics => ({
    connected: false,
    connectionsTotal: 0,
    reconnectsTotal: 0,
    malformedFramesTotal: 0,
    oversizedFramesTotal: 0,
    duplicateFramesTotal: 0,
    outOfOrderFramesTotal: 0,
    lagMilliseconds: null,
    lastAcknowledgedCursor: null,
    lastEventReceivedAtMs: null,
});

export const toAtEvent = (event: JetstreamCommitEvent): unknown => {
    const commit = event.commit;
    return {
        seq: event.seq,
        receivedAt: event.time,
        action: commit.operation,
        uri: `at://${event.did}/${commit.collection}/${commit.rkey}`,
        collection: commit.collection,
        authorDid: event.did,
        ...('cid' in commit ? { cid: String(commit.cid) } : {}),
        revision: commit.rev,
        ...('record' in commit ? { record: commit.record } : {}),
        ...(commit.operation === 'delete'
            ? { deleteReason: 'deleted-upstream' }
            : {}),
    };
};

export class JetstreamV2EventSource implements AtEventSource {
    private metrics = initialMetrics();
    private lastEventTimeMs: number | null = null;
    private abort: AbortController | null = null;
    private task: Promise<void> | null = null;
    private readonly relevantDids: Set<string>;
    private readonly collections: ReadonlySet<string>;
    private readonly idleTimeoutMs: number;
    // The SDK would redial a dropped socket with the last server's `seq`, which
    // another server reads as a different moment. Reconnect here instead.
    private readonly liveTransport = websocketTransport({
        shouldReconnect: false,
        onConnect: () => console.log('[indexer] Jetstream v2 socket connected.'),
        onDisconnect: () =>
            console.warn('[indexer] Jetstream v2 socket disconnected.'),
    });

    constructor(private readonly options: JetstreamV2EventSourceOptions) {
        if (options.collections.length === 0) {
            throw new Error('Jetstream v2 requires collection filters.');
        }
        this.relevantDids = new Set(options.relevantDids);
        this.collections = new Set(options.collections);
        this.idleTimeoutMs = options.idleTimeoutMs ?? DEFAULT_IDLE_TIMEOUT_MS;
        if (!(this.idleTimeoutMs > 0)) {
            throw new RangeError('Jetstream v2 idleTimeoutMs must be > 0.');
        }
    }

    async start(
        cursor: number | null,
        onEvent: AtEventHandler,
        onControlCursor?: AtCursorHandler,
        onResume?: () => void,
    ): Promise<void> {
        if (this.task)
            throw new Error('Jetstream v2 source is already running.');
        this.abort = new AbortController();
        this.metrics = initialMetrics();
        this.lastEventTimeMs = null;
        this.metrics.lastAcknowledgedCursor = cursor;
        const clientOptions: JetstreamOpts = {
            service: sdkServiceUrl(this.options.service),
            apiKey: this.options.apiKey,
        };
        const client =
            this.options.createClient?.(clientOptions) ??
            new Jetstream(clientOptions);
        this.task = this.streamWithReconnect(
            client,
            onEvent,
            onControlCursor,
            onResume,
        ).finally(() => {
            this.metrics.connected = false;
        });
        void this.task.catch((error) => {
            console.error(
                '[indexer] Jetstream v2 stream stopped unexpectedly.',
                errorMetadata(error),
            );
        });
    }

    async stop(): Promise<void> {
        if (!this.task) return;
        this.abort?.abort();
        await this.task.catch((error) => {
            if (!this.abort?.signal.aborted) throw error;
        });
        this.task = null;
        this.abort = null;
        this.metrics.connected = false;
    }

    getMetrics(): EventSourceMetrics {
        return { ...this.metrics, lagMilliseconds: this.lastEventTimeMs === null ? null : Math.max(0, Date.now() - this.lastEventTimeMs) };
    }

    private async streamWithReconnect(
        client: Pick<Jetstream, 'live'>,
        onEvent: AtEventHandler,
        onControlCursor?: AtCursorHandler,
        onResume?: () => void,
    ): Promise<void> {
        const signal = this.abort!.signal;
        let retryDelayMs = 1_000;
        while (!signal.aborted) {
            const priorCursor = this.metrics.lastAcknowledgedCursor;
            if (!canResumeFrom(priorCursor)) {
                this.options.onPositionExpired();
                return;
            }
            onResume?.();
            this.metrics.connected = true;
            this.metrics.connectionsTotal += 1;
            if (this.metrics.connectionsTotal > 1) this.metrics.reconnectsTotal += 1;
            // Each attempt gets its own signal so the idle watchdog can drop a
            // connection (or a hung handshake) without stopping the source.
            const attempt = new AbortController();
            const forwardStop = () => attempt.abort();
            signal.addEventListener('abort', forwardStop, { once: true });
            const attemptStartedAt = Date.now();
            let idleTimedOut = false;
            const watchdog = setInterval(() => {
                const quietMs =
                    Date.now() -
                    Math.max(attemptStartedAt, this.metrics.lastEventReceivedAtMs ?? 0);
                if (idleTimedOut || quietMs < this.idleTimeoutMs) return;
                idleTimedOut = true;
                console.error(
                    `[indexer] Jetstream v2 received no event for ${Math.round(quietMs / 1_000)} s; dropping the connection.`,
                );
                attempt.abort();
            }, Math.max(10, Math.min(5_000, Math.floor(this.idleTimeoutMs / 4))));
            try {
                await this.consume(client, priorCursor, attempt.signal, onEvent, onControlCursor);
                if (!signal.aborted && !idleTimedOut) {
                    console.error('[indexer] Jetstream v2 stream ended unexpectedly; reconnecting.');
                }
            } catch (error) {
                if (signal.aborted) return;
                if (!idleTimedOut) {
                    console.error(
                        '[indexer] Jetstream v2 stream stopped unexpectedly.',
                        errorMetadata(error),
                    );
                }
            } finally {
                clearInterval(watchdog);
                signal.removeEventListener('abort', forwardStop);
                this.metrics.connected = false;
            }
            if (signal.aborted) return;
            if (this.metrics.lastAcknowledgedCursor !== priorCursor) retryDelayMs = 1_000;
            console.warn(
                `[indexer] Jetstream v2 reconnecting in ${retryDelayMs} ms from ${new Date(this.metrics.lastAcknowledgedCursor! / 1_000).toISOString()}.`,
            );
            try {
                await delay(retryDelayMs, undefined, { signal });
            } catch (error) {
                if (signal.aborted) return;
                throw error;
            }
            retryDelayMs = Math.min(retryDelayMs * 2, 30_000);
        }
    }

    private async consume(
        client: Pick<Jetstream, 'live'>,
        position: number,
        signal: AbortSignal,
        onEvent: AtEventHandler,
        onControlCursor?: AtCursorHandler,
    ): Promise<void> {
        let skippedAhead = false;
        for await (const received of client.live({
            cursor: {
                load: async () => position - RESUME_OVERLAP_US,
                save: async () => undefined,
            },
            collections: this.options.collections.map(
                (collection) => collection as CollectionFilter,
            ),
            kinds: ['commit', 'identity', 'account', 'sync'],
            signal,
            liveTransport: this.liveTransport,
            onError: () => {
                this.metrics.malformedFramesTotal += 1;
            },
            onInfo: ({ name }) => {
                skippedAhead ||= name === 'OutdatedCursor';
            },
        })) {
            if (skippedAhead) {
                throw Object.assign(
                    new Error('Jetstream v2 no longer holds the saved position.'),
                    { name: 'OutdatedCursorError' },
                );
            }
            this.metrics.lastEventReceivedAtMs = Date.now();
            const event = withEventCursor(received);
            // Repeats are applied again rather than skipped: one of them may be
            // an event the previous server had not sent yet. Stored records
            // ignore anything older than what they already hold.
            const repeated = event.seq <= this.metrics.lastAcknowledgedCursor!;
            if (repeated) this.metrics.duplicateFramesTotal += 1;
            if (
                event.kind === 'commit' &&
                !this.collections.has(event.commit.collection)
            ) {
                // The server filter is not the only guard: an unsubscribed
                // collection must never reach projection (ADR 0003). Count it
                // like v1 does and advance the cursor past it.
                this.metrics.malformedFramesTotal += 1;
                if (!repeated) await onControlCursor?.(event.seq);
            } else if (event.kind === 'commit') {
                this.relevantDids.add(event.did);
                await onEvent(toAtEvent(event));
            } else {
                if (this.relevantDids.has(event.did)) {
                    await this.options.controls[event.kind](event as never);
                }
                if (!repeated) await onControlCursor?.(event.seq);
            }
            this.lastEventTimeMs = event.seq / 1_000;
            if (!repeated) this.metrics.lastAcknowledgedCursor = event.seq;
            this.metrics.lagMilliseconds = Math.max(
                0,
                Date.now() - this.lastEventTimeMs,
            );
        }
    }
}
