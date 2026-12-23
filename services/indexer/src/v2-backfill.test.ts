import type { EventBatch, RawEvent, SnapshotOpts } from '@bsky/jetstream';
import { describe, expect, it, vi } from 'vitest';
import { runJetstreamV2Backfill } from './v2-backfill.js';

const collection = 'app.patchwork.aid.post';

describe('runJetstreamV2Backfill', () => {
    it('snapshots commits globally and controls only for discovered DIDs', async () => {
        const snapshots: SnapshotOpts[] = [];
        const commit = {
            did: 'did:plc:alice',
            seq: 10,
            time: '2026-08-15T12:00:00.000Z',
            kind: 'commit',
            commit: {
                operation: 'create',
                collection,
                rkey: 'one',
                rev: '3jzfcijpj2z2a',
                cid: 'bafy-record',
                record: { $type: collection, title: 'Help' },
            },
        } as unknown as RawEvent;
        const control = {
            did: 'did:plc:alice',
            seq: 11,
            time: '2026-08-15T12:00:01.000Z',
            kind: 'sync',
            sync: { did: 'did:plc:alice', rev: '3jzfcijpj2z2b' },
        } as unknown as RawEvent;
        const client = {
            snapshotRawBatches: (options: SnapshotOpts) => {
                snapshots.push(options);
                return (async function* (): AsyncGenerator<
                    EventBatch<RawEvent>
                > {
                    yield {
                        events: options.kinds?.includes('commit')
                            ? [commit]
                            : [control],
                        lastCursor: 20,
                    };
                })();
            },
        };
        const onCommit = vi.fn().mockResolvedValue(undefined);
        const onControl = vi.fn().mockResolvedValue(undefined);
        const saveCheckpoint = vi.fn().mockResolvedValue(undefined);
        const sixHoursAgo = (Date.now() - 6 * 3_600_000) * 1_000;

        await expect(
            runJetstreamV2Backfill({
                client,
                collections: [collection],
                onCommit,
                onControl,
                saveCheckpoint,
            }),
        ).resolves.toEqual({
            resumeFrom: expect.any(Number),
            commits: 1,
            controls: 1,
            relevantDids: 1,
        });
        expect(snapshots).toEqual([
            expect.objectContaining({
                afterSeq: 0,
                collections: [collection],
                kinds: ['commit'],
            }),
            expect.objectContaining({
                afterSeq: 0,
                dids: ['did:plc:alice'],
                kinds: ['identity', 'account', 'sync'],
            }),
        ]);
        const noon = Date.parse('2026-08-15T12:00:00.000Z') * 1_000;
        expect(onCommit).toHaveBeenCalledExactlyOnceWith(
            expect.objectContaining({ seq: noon }),
        );
        expect(onControl).toHaveBeenCalledExactlyOnceWith(
            expect.objectContaining({ seq: noon + 1_000_000 }),
        );
        // The archive stops short of live, so the live stream resumes earlier.
        const [resumeFrom] = saveCheckpoint.mock.calls[0]!;
        expect(resumeFrom).toBeGreaterThanOrEqual(sixHoursAgo);
        expect(resumeFrom).toBeLessThan(sixHoursAgo + 60_000_000);
    });

    it('skips snapshot commits outside the requested collections', async () => {
        const commit = (did: string, seq: number, commitCollection: string) => ({
            did, seq, time: '2026-08-15T12:00:00.000Z', kind: 'commit',
            commit: {
                operation: 'create', collection: commitCollection, rkey: `r${seq}`,
                rev: '3jzfcijpj2z2a', cid: 'bafy-record', record: { $type: commitCollection },
            },
        }) as unknown as RawEvent;
        const snapshots: SnapshotOpts[] = [];
        const client = {
            snapshotRawBatches: (options: SnapshotOpts) => {
                snapshots.push(options);
                return (async function* (): AsyncGenerator<EventBatch<RawEvent>> {
                    yield {
                        events: options.kinds?.includes('commit')
                            ? [commit('did:plc:mallory', 10, 'app.patchwork.moderation.report'),
                                commit('did:plc:alice', 11, collection)]
                            : [],
                        lastCursor: 30,
                    };
                })();
            },
        };
        const onCommit = vi.fn().mockResolvedValue(undefined);

        await expect(runJetstreamV2Backfill({
            client, collections: [collection], onCommit,
            onControl: vi.fn(), saveCheckpoint: vi.fn().mockResolvedValue(undefined),
        })).resolves.toMatchObject({ commits: 1, relevantDids: 1 });
        expect(onCommit).toHaveBeenCalledTimes(1);
        expect(onCommit).toHaveBeenCalledWith(expect.objectContaining({ did: 'did:plc:alice' }));
        expect(snapshots[1]).toMatchObject({ dids: ['did:plc:alice'] });
    });

    it('does not request network-wide controls when no commit DID exists', async () => {
        const snapshotRawBatches = vi.fn(() =>
            (async function* (): AsyncGenerator<EventBatch<RawEvent>> {
                yield { events: [], lastCursor: 40 };
            })(),
        );
        const client = {
            snapshotRawBatches,
        };
        const saveCheckpoint = vi.fn().mockResolvedValue(undefined);

        await runJetstreamV2Backfill({
            client,
            collections: [collection],
            onCommit: vi.fn(),
            onControl: vi.fn(),
            saveCheckpoint,
        });

        expect(snapshotRawBatches).toHaveBeenCalledTimes(1);
        expect(saveCheckpoint).toHaveBeenCalledTimes(1);
    });
});
