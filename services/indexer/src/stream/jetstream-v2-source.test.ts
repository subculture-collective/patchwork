import type { Jetstream, LiveOpts, TypedEvent } from '@bsky/jetstream';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { eventCursor, JetstreamV2EventSource } from './jetstream-v2-source.js';

const collection = 'app.patchwork.aid.post';
const OVERLAP_US = 60_000_000;

// Positions are event times. at(43) is 43 microseconds after a recent moment.
const base = Date.now() * 1_000 - 10_000_000;
const at = (offset: number): number => base + offset;
const iso = (cursor: number): string =>
    `${new Date(Math.floor(cursor / 1_000)).toISOString().slice(0, -1)}${String(cursor % 1_000).padStart(3, '0')}Z`;
const requested = async (options?: LiveOpts): Promise<number> =>
    (await options!.cursor!.load())! + OVERLAP_US;

const waitFor = async (predicate: () => boolean): Promise<void> => {
    const deadline = Date.now() + 4_000;
    while (!predicate()) {
        if (Date.now() >= deadline) throw new Error('Timed out.');
        await new Promise(resolve => setTimeout(resolve, 5));
    }
};

describe('JetstreamV2EventSource', () => {
    afterEach(() => vi.restoreAllMocks());

    const control = (offset: number, seq = offset): TypedEvent => ({
        did: 'did:plc:unrelated', seq, time: iso(at(offset)),
        kind: 'account', account: { did: 'did:plc:unrelated', active: true },
    }) as TypedEvent;

    const reconnectSource = (
        live: (options?: LiveOpts) => AsyncGenerator<TypedEvent>,
        idleTimeoutMs?: number,
        onPositionExpired: () => void = () => undefined,
    ) =>
        new JetstreamV2EventSource({
            service: 'https://jetstream.us-east.bsky.network',
            apiKey: 'test-replay-key', collections: [collection],
            controls: {
                identity: async () => undefined,
                account: async () => undefined,
                sync: async () => undefined,
            },
            ...(idleTimeoutMs === undefined ? {} : { idleTimeoutMs }),
            onPositionExpired,
            createClient: () => ({ live }) as Pick<Jetstream, 'live'>,
        });

    const untilAborted = (signal: AbortSignal | undefined) =>
        new Promise<never>((_resolve, reject) => {
            signal!.addEventListener('abort', () => reject(new Error('aborted')), { once: true });
        });

    it('drops a connection that goes quiet and resumes from the last acknowledged position', async () => {
        const log = vi.spyOn(console, 'error').mockImplementation(() => undefined);
        vi.spyOn(console, 'warn').mockImplementation(() => undefined);
        const cursors: number[] = [];
        const source = reconnectSource(options => (async function* () {
            cursors.push(await requested(options));
            if (cursors.length === 1) {
                yield control(43);
                // The TCP connection stays open but nothing more arrives.
                await untilAborted(options?.signal);
            }
            yield control(44);
        })(), 100);
        const before = Date.now();
        await source.start(at(42), async () => undefined);
        try {
            await waitFor(() => source.getMetrics().lastAcknowledgedCursor === at(44));
            expect(cursors).toEqual([at(42), at(43)]);
            expect(source.getMetrics()).toMatchObject({ connectionsTotal: 2, reconnectsTotal: 1 });
            expect(source.getMetrics().lastEventReceivedAtMs).toBeGreaterThanOrEqual(before);
            expect(log).toHaveBeenCalledWith(expect.stringMatching(/received no event for \d+ s; dropping the connection/));
            expect(log).not.toHaveBeenCalledWith('[indexer] Jetstream v2 stream stopped unexpectedly.', expect.anything());
        } finally { await source.stop(); }
    });

    it('gives up on a connection that never delivers its first event', async () => {
        vi.spyOn(console, 'error').mockImplementation(() => undefined);
        vi.spyOn(console, 'warn').mockImplementation(() => undefined);
        const cursors: number[] = [];
        const source = reconnectSource(options => (async function* () {
            cursors.push(await requested(options));
            // A handshake that never completes yields nothing at all.
            if (cursors.length === 1) await untilAborted(options?.signal);
            yield control(43);
        })(), 100);
        await source.start(at(42), async () => undefined);
        try {
            expect(source.getMetrics().lastEventReceivedAtMs).toBeNull();
            await waitFor(() => source.getMetrics().lastAcknowledgedCursor === at(43));
            expect(cursors).toEqual([at(42), at(42)]);
        } finally { await source.stop(); }
    });

    it('rejects a non-positive idle timeout', () => {
        expect(() => reconnectSource(async function* () { /* unused */ }, 0)).toThrow(RangeError);
    });

    it('reconnects after failure from the last acknowledged position without skipping a failed handler', async () => {
        vi.spyOn(console, 'error').mockImplementation(() => undefined);
        const cursors: number[] = [];
        const source = reconnectSource(options => (async function* () {
            cursors.push(await requested(options));
            if (cursors.length === 1) { yield control(43); yield control(44); }
            else yield control(44);
        })());
        let fail = true;
        const acknowledged: number[] = [];
        await source.start(at(42), async () => undefined, async cursor => {
            if (cursor === at(44) && fail) { fail = false; throw new Error('DB unavailable'); }
            acknowledged.push(cursor);
        });
        try {
            await waitFor(() => source.getMetrics().lastAcknowledgedCursor === at(44));
            expect(cursors).toEqual([at(42), at(43)]);
            expect(acknowledged).toEqual([at(43), at(44)]);
            expect(source.getMetrics()).toMatchObject({ connectionsTotal: 2, reconnectsTotal: 1 });
        } finally { await source.stop(); }
    });

    it('reconnects when the stream ends without an error', async () => {
        vi.spyOn(console, 'error').mockImplementation(() => undefined);
        const cursors: number[] = [];
        const source = reconnectSource(options => (async function* () {
            cursors.push(await requested(options));
            yield control(cursors.length === 1 ? 43 : 44);
        })());
        await source.start(at(42), async () => undefined);
        try {
            await waitFor(() => source.getMetrics().lastAcknowledgedCursor === at(44));
            expect(cursors).toEqual([at(42), at(43)]);
        } finally { await source.stop(); }
    });

    it('recovers from a transport rejection using the saved startup cursor', async () => {
        vi.spyOn(console, 'error').mockImplementation(() => undefined);
        const cursors: number[] = [];
        const source = reconnectSource(options => (async function* () {
            cursors.push(await requested(options));
            if (cursors.length === 1) throw new Error('network unavailable');
            yield control(43);
        })());
        await source.start(at(42), async () => undefined);
        try {
            await waitFor(() => source.getMetrics().lastAcknowledgedCursor === at(43));
            expect(cursors).toEqual([at(42), at(42)]);
        } finally { await source.stop(); }
    });

    it('aborts the active stream on shutdown without logging a failure or reconnecting', async () => {
        const log = vi.spyOn(console, 'error').mockImplementation(() => undefined);
        const source = reconnectSource(options => (async function* () {
            yield control(43);
            await new Promise<void>((_resolve, reject) => {
                options!.signal!.addEventListener('abort', () => reject(new Error('aborted')), { once: true });
            });
        })());
        await source.start(at(42), async () => undefined);
        await waitFor(() => source.getMetrics().lastAcknowledgedCursor === at(43));
        await source.stop();
        expect(log).not.toHaveBeenCalled();
        expect(source.getMetrics()).toMatchObject({ connected: false, connectionsTotal: 1, reconnectsTotal: 0 });
    });

    it('backs off repeated failures and cancels the pending retry on shutdown', async () => {
        vi.spyOn(console, 'error').mockImplementation(() => undefined);
        const attempts: number[] = [];
        const source = reconnectSource(() => (async function* () {
            attempts.push(Date.now());
            throw new Error('transport unavailable');
        })());
        await source.start(at(42), async () => undefined);
        try {
            await waitFor(() => attempts.length === 3);
            expect(attempts[1]! - attempts[0]!).toBeGreaterThanOrEqual(900);
            expect(attempts[2]! - attempts[1]!).toBeGreaterThanOrEqual(1_900);
            expect(source.getMetrics().connected).toBe(false);
            const stoppedAt = Date.now();
            await source.stop();
            expect(Date.now() - stoppedAt).toBeLessThan(500);
            expect(source.getMetrics()).toMatchObject({ connected: false, lastAcknowledgedCursor: at(42) });
            await new Promise(resolve => setTimeout(resolve, 100));
            expect(attempts).toHaveLength(3);
        } finally { await source.stop(); }
    });

    it('handles every event kind deliberately', async () => {
        const events = [
            {
                did: 'did:plc:alice',
                seq: 1,
                time: iso(at(1)),
                kind: 'identity',
                identity: { did: 'did:plc:alice', handle: 'alice.test' },
            },
            {
                did: 'did:plc:alice',
                seq: 2,
                time: iso(at(2)),
                kind: 'account',
                account: { did: 'did:plc:alice', active: false },
            },
            {
                did: 'did:plc:alice',
                seq: 3,
                time: iso(at(3)),
                kind: 'sync',
                sync: { did: 'did:plc:alice', rev: '3jzfcijpj2z2a' },
            },
            {
                did: 'did:plc:bob',
                seq: 4,
                time: iso(at(4)),
                kind: 'commit',
                commit: {
                    operation: 'create',
                    collection,
                    rkey: 'one',
                    rev: '3jzfcijpj2z2b',
                    cid: 'bafy-record',
                    record: { $type: collection, title: 'Help' },
                },
            },
        ] as unknown as TypedEvent[];
        let liveOptions: LiveOpts | undefined;
        const controls: string[] = [];
        const controlCursors: number[] = [];
        const commits: unknown[] = [];
        const source = new JetstreamV2EventSource({
            service: 'wss://jetstream.us-east.bsky.network/subscribe',
            apiKey: 'test-replay-key',
            collections: [collection],
            relevantDids: ['did:plc:alice'],
            onPositionExpired: () => undefined,
            controls: {
                identity: async event => {
                    controls.push(`identity:${event.seq}`);
                },
                account: async event => {
                    controls.push(`account:${event.seq}`);
                },
                sync: async event => {
                    controls.push(`sync:${event.seq}`);
                },
            },
            createClient: options => {
                expect(options).toEqual({
                    service: 'https://jetstream.us-east.bsky.network/',
                    apiKey: 'test-replay-key',
                });
                return {
                    live: (options?: LiveOpts) => {
                        liveOptions = options;
                        return (async function* () {
                            yield* events;
                        })();
                    },
                } as Pick<Jetstream, 'live'>;
            },
        });

        await source.start(
            at(0),
            async event => {
                commits.push(event);
            },
            async cursor => {
                controlCursors.push(cursor);
            },
        );
        await waitFor(() => source.getMetrics().lastAcknowledgedCursor === at(4));

        expect(liveOptions).toMatchObject({
            kinds: ['commit', 'identity', 'account', 'sync'],
        });
        expect(controls).toEqual([`identity:${at(1)}`, `account:${at(2)}`, `sync:${at(3)}`]);
        expect(controlCursors).toEqual([at(1), at(2), at(3)]);
        expect(commits).toEqual([
            expect.objectContaining({
                seq: at(4),
                action: 'create',
                uri: `at://did:plc:bob/${collection}/one`,
                cid: 'bafy-record',
            }),
        ]);
        expect(source.getMetrics().malformedFramesTotal).toBe(0);
        await source.stop();
    });

    it.each([
        ['lower', -500_000_000],
        ['higher', 500_000_000],
    ])('resumes by time on a server whose numbers are %s', async (_label, shift) => {
        vi.spyOn(console, 'error').mockImplementation(() => undefined);
        vi.spyOn(console, 'warn').mockImplementation(() => undefined);
        const first = 29_800_000_000;
        const cursors: number[] = [];
        const source = reconnectSource(options => (async function* () {
            cursors.push(await requested(options));
            if (cursors.length === 1) { yield control(43, first); return; }
            // Within the overlap: one repeat, and one the first server missed.
            yield control(41, first + shift);
            yield control(43, first + shift + 1);
            yield control(44, first + shift + 2);
        })());
        const acknowledged: number[] = [];
        await source.start(at(42), async () => undefined, async cursor => {
            acknowledged.push(cursor);
        });
        try {
            await waitFor(() => source.getMetrics().lastAcknowledgedCursor === at(44));
            expect(cursors).toEqual([at(42), at(43)]);
            expect(acknowledged).toEqual([at(43), at(44)]);
            expect(source.getMetrics().duplicateFramesTotal).toBe(2);
        } finally { await source.stop(); }
    });

    it('applies commits from the overlap without moving the position back', async () => {
        const commit = {
            did: 'did:plc:bob', seq: 9, time: iso(at(-1_000_000)), kind: 'commit',
            commit: {
                operation: 'create', collection, rkey: 'late', rev: '3jzfcijpj2z2b',
                cid: 'bafy-record', record: { $type: collection },
            },
        } as unknown as TypedEvent;
        const source = reconnectSource(options => (async function* () {
            yield commit;
            await untilAborted(options?.signal);
        })());
        const events: unknown[] = [];
        await source.start(at(42), async event => { events.push(event); });
        try {
            await waitFor(() => source.getMetrics().duplicateFramesTotal === 1);
            expect(events).toEqual([expect.objectContaining({ seq: at(-1_000_000) })]);
            expect(source.getMetrics().lastAcknowledgedCursor).toBe(at(42));
        } finally { await source.stop(); }
    });

    it.each([
        ['missing', null],
        ['older than the live stream keeps', (Date.now() - 36 * 3_600_000) * 1_000],
        ['a server-specific number', 29_800_000_000],
    ])('asks for a rebuild when the position is %s', async (_label, cursor) => {
        const live = vi.fn();
        const expired = vi.fn();
        const source = reconnectSource(live, undefined, expired);
        await source.start(cursor, async () => undefined);
        await waitFor(() => expired.mock.calls.length > 0);
        expect(expired).toHaveBeenCalledTimes(1);
        expect(live).not.toHaveBeenCalled();
        await source.stop();
    });

    it('stops instead of skipping ahead when the server no longer holds the position', async () => {
        const log = vi.spyOn(console, 'error').mockImplementation(() => undefined);
        vi.spyOn(console, 'warn').mockImplementation(() => undefined);
        const source = reconnectSource(options => (async function* () {
            options!.onInfo!({ name: 'OutdatedCursor' });
            yield control(44);
        })());
        const acknowledged = vi.fn();
        await source.start(at(42), async () => undefined, acknowledged);
        try {
            await waitFor(() => log.mock.calls.length > 0);
            expect(log).toHaveBeenCalledWith(
                '[indexer] Jetstream v2 stream stopped unexpectedly.',
                { name: 'OutdatedCursorError' },
            );
            expect(acknowledged).not.toHaveBeenCalled();
            expect(source.getMetrics().lastAcknowledgedCursor).toBe(at(42));
        } finally { await source.stop(); }
    });

    it('reads event times to the microsecond', () => {
        expect(eventCursor('2026-12-23T17:04:22.144021Z')).toBe(1_798_045_462_144_021);
        expect(eventCursor('2026-12-23T17:04:22.144Z')).toBe(1_798_045_462_144_000);
        expect(() => eventCursor('')).toThrow('no valid time');
    });

    it('acknowledges but does not persist controls for unrelated DIDs', async () => {
        const controls = vi.fn().mockResolvedValue(undefined);
        const controlCursors: number[] = [];
        const source = new JetstreamV2EventSource({
            service: 'https://jetstream.us-east.bsky.network',
            apiKey: 'test-replay-key',
            collections: [collection],
            relevantDids: [],
            onPositionExpired: () => undefined,
            controls: {
                identity: controls,
                account: controls,
                sync: controls,
            },
            createClient: () =>
                ({
                    live: () =>
                        (async function* () {
                            yield {
                                did: 'did:plc:unrelated',
                                seq: 8,
                                time: iso(at(8)),
                                kind: 'identity',
                                identity: { did: 'did:plc:unrelated' },
                            } as unknown as TypedEvent;
                        })(),
                }) as Pick<Jetstream, 'live'>,
        });

        await source.start(at(0), async () => undefined, async cursor => {
            controlCursors.push(cursor);
        });
        await waitFor(() => source.getMetrics().lastAcknowledgedCursor === at(8));

        expect(controls).not.toHaveBeenCalled();
        expect(controlCursors).toEqual([at(8)]);
        await source.stop();
    });

    it('skips commits outside the subscribed collections and advances past them', async () => {
        const commit = (seq: number, commitCollection: string) => ({
            did: 'did:plc:bob', seq, time: iso(at(seq)), kind: 'commit',
            commit: {
                operation: 'create', collection: commitCollection, rkey: `r${seq}`,
                rev: '3jzfcijpj2z2b', cid: 'bafy-record', record: { $type: commitCollection },
            },
        }) as unknown as TypedEvent;
        const controls = vi.fn().mockResolvedValue(undefined);
        const source = new JetstreamV2EventSource({
            service: 'https://jetstream.us-east.bsky.network',
            apiKey: 'test-replay-key', collections: [collection], relevantDids: [],
            onPositionExpired: () => undefined,
            controls: { identity: controls, account: controls, sync: controls },
            createClient: () => ({
                live: () => (async function* () {
                    yield commit(5, 'app.patchwork.conversation.meta');
                    yield {
                        did: 'did:plc:bob', seq: 6, time: iso(at(6)),
                        kind: 'sync', sync: { did: 'did:plc:bob', rev: '3jzfcijpj2z2c' },
                    } as unknown as TypedEvent;
                    yield commit(7, collection);
                })(),
            }) as Pick<Jetstream, 'live'>,
        });
        const events: unknown[] = [];
        const controlCursors: number[] = [];
        await source.start(at(0), async event => { events.push(event); }, async cursor => {
            controlCursors.push(cursor);
        });
        try {
            await waitFor(() => source.getMetrics().lastAcknowledgedCursor === at(7));
            expect(events).toEqual([expect.objectContaining({ seq: at(7), collection })]);
            expect(controlCursors).toEqual([at(5), at(6)]);
            // The skipped commit must not make its author's controls relevant.
            expect(controls).not.toHaveBeenCalled();
            expect(source.getMetrics().malformedFramesTotal).toBe(1);
        } finally { await source.stop(); }
    });

    it('logs only sanitized metadata when the stream fails', async () => {
        const consoleError = vi
            .spyOn(console, 'error')
            .mockImplementation(() => undefined);
        const source = new JetstreamV2EventSource({
            service: 'https://jetstream.us-east.bsky.network',
            apiKey: 'secret-replay-key',
            collections: [collection],
            onPositionExpired: () => undefined,
            controls: {
                identity: async () => undefined,
                account: async () => undefined,
                sync: async () => undefined,
            },
            createClient: () =>
                ({
                    live: () =>
                        (async function* () {
                            throw Object.assign(new Error('secret-replay-key'), {
                                code: '22007',
                            });
                        })(),
                }) as Pick<Jetstream, 'live'>,
        });

        await source.start(at(0), async () => undefined);
        await waitFor(() => !source.getMetrics().connected);

        expect(consoleError).toHaveBeenCalledWith(
            '[indexer] Jetstream v2 stream stopped unexpectedly.',
            { name: 'Error', code: '22007' },
        );
        expect(JSON.stringify(consoleError.mock.calls)).not.toContain(
            'secret-replay-key',
        );
        consoleError.mockRestore();
        await source.stop();
    });
});
