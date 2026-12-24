// @vitest-environment jsdom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import {
    consentToExactLocationViaApi,
    fetchExactLocationSessionViaApi,
    revokeExactLocationSessionViaApi,
} from './api-client';
import { ExactLocationExchange } from './exact-location-exchange';

const locale = { t: (key: string) => key };
vi.mock('../i18n', () => ({ useLocale: () => locale }));
vi.mock('./api-client', () => ({
    consentToExactLocationViaApi: vi.fn(),
    fetchExactLocationSessionViaApi: vi.fn(),
    revokeExactLocationSessionViaApi: vi.fn(async () => ({ ok: true })),
    sendExactLocationSignalViaApi: vi.fn(async () => ({ ok: true })),
}));

class Peer {
    static all: Peer[] = [];
    connectionState = 'new';
    remoteDescription = null;
    onconnectionstatechange: (() => void) | null = null;
    channel: Record<string, any> = { send() {}, close() {} };
    constructor(readonly configuration: unknown) { Peer.all.push(this); }
    createDataChannel() { return this.channel; }
    async createOffer() { return { type: 'offer', sdp: 'fictional' }; }
    async setLocalDescription() {}
    close() { this.connectionState = 'closed'; }
}

const answer = { ok: true, data: { session: {
    id: 'session', status: 'active', role: 'offerer', singleUse: true,
    issuedAt: '2026-12-01T00:00:00Z', expiresAt: '2026-12-01T00:05:00Z',
    participantProof: 'mine', expectedPeerProof: 'theirs', signals: [],
} } };
const consent = vi.mocked(consentToExactLocationViaApi);
const poll = vi.mocked(fetchExactLocationSessionViaApi);
const revoke = vi.mocked(revokeExactLocationSessionViaApi);
let host: HTMLElement;
let root: Root;
/** Ends the server's answer that the page is waiting for. */
let arrive: () => void;

const press = (key: string) => act(async () => {
    [...host.querySelectorAll('button')].find(button => button.textContent === key)!.click();
});
const later = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });

beforeEach(async () => {
    vi.useFakeTimers({ now: new Date('2026-12-01T00:00:00Z') });
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    vi.stubGlobal('RTCPeerConnection', Peer);
    Peer.all = [];
    consent.mockReset().mockResolvedValue(answer as never);
    poll.mockReset().mockImplementation(() => new Promise(resolve => { arrive = () => resolve(answer as never); }));
    revoke.mockClear();
    host = document.createElement('div');
    root = createRoot(host);
    await act(async () => root.render(<ExactLocationExchange connectionId='connection' />));
});
afterEach(async () => {
    await act(async () => root.unmount());
    vi.useRealTimers();
    vi.unstubAllGlobals();
});

const ends: [string, () => Promise<void>, string | null][] = [
    ['the connection fails', () => act(async () => {
        Peer.all[0]!.connectionState = 'failed';
        Peer.all[0]!.onconnectionstatechange!();
    }), 'exactLocation.interrupted'],
    ['the person presses Stop', () => press('exactLocation.stop'), 'exactLocation.stopped'],
    ['the person leaves the page', () => act(async () => root.unmount()), null],
];
it.each(ends)('starts nothing from an answer that arrives after %s', async (_, end, notice) => {
    await press('exactLocation.start');
    expect(Peer.all).toHaveLength(1);
    expect(poll).toHaveBeenCalledTimes(1);
    await end();
    await act(async () => arrive());
    await later(5_000);
    expect(Peer.all).toHaveLength(1);
    expect(poll).toHaveBeenCalledTimes(1);
    if (notice) expect(host.textContent).toContain(notice);
});

it('starts nothing when the person stops before the server has answered the consent', async () => {
    let agree = () => {};
    consent.mockImplementation(() => new Promise(resolve => { agree = () => resolve(answer as never); }));
    await press('exactLocation.start');
    await press('exactLocation.stop');
    await act(async () => agree());
    await later(5_000);
    expect(Peer.all).toHaveLength(0);
    expect(poll).not.toHaveBeenCalled();
});

it('keeps asking for news while an attempt is running', async () => {
    await press('exactLocation.start');
    await act(async () => arrive());
    await later(1_000);
    expect(poll).toHaveBeenCalledTimes(2);
    expect(Peer.all).toHaveLength(1);
});

it('connects through the relay when the session has one, and directly when it has none', async () => {
    const relay = {
        iceServers: [{ urls: ['turn:relay.example.org:3478'], username: 'fictional', credential: 'fictional' }],
        iceTransportPolicy: 'relay',
    };
    consent.mockResolvedValueOnce({ ok: true, data: { session: { ...answer.data.session, ...relay } } } as never);
    await press('exactLocation.start');
    await press('exactLocation.stop');
    await press('exactLocation.start');
    expect(Peer.all.map(peer => peer.configuration)).toEqual([
        relay, { iceServers: [], iceTransportPolicy: 'all' },
    ]);
});

it('gives up after 25 seconds without a connection and can start again', async () => {
    poll.mockResolvedValue(answer as never);
    await press('exactLocation.start');
    await later(24_900);
    expect(host.textContent).toContain('exactLocation.establishing');
    await later(100);
    expect(host.textContent).toContain('exactLocation.timedOut');
    expect(Peer.all[0]!.connectionState).toBe('closed');
    expect(revoke).toHaveBeenCalledExactlyOnceWith('connection');
    const asked = poll.mock.calls.length;
    await later(5_000);
    expect(poll).toHaveBeenCalledTimes(asked);
    await press('exactLocation.start');
    expect(Peer.all).toHaveLength(2);
    expect(host.textContent).toContain('exactLocation.establishing');
});

it('ends the time limit with its attempt', async () => {
    poll.mockResolvedValue(answer as never);
    await press('exactLocation.start');
    await later(20_000);
    await press('exactLocation.stop');
    await press('exactLocation.start');
    revoke.mockClear();
    await later(10_000);
    expect(host.textContent).toContain('exactLocation.establishing');
    expect(revoke).not.toHaveBeenCalled();
});

it('leaves room for two people behind one network address', async () => {
    poll.mockResolvedValue(answer as never);
    await press('exactLocation.start');
    await later(24_000);
    await act(async () => Peer.all[0]!.channel['onmessage']({ data: JSON.stringify({ kind: 'auth', proof: 'theirs' }) }));
    await later(36_000);
    // The API answers 120 reads a minute for one address, whoever asks and whatever for.
    expect(poll.mock.calls.length).toBeLessThan(50);
});

it('has no time limit once the other person is confirmed', async () => {
    poll.mockResolvedValue(answer as never);
    await press('exactLocation.start');
    await act(async () => Peer.all[0]!.channel['onmessage']({ data: JSON.stringify({ kind: 'auth', proof: 'theirs' }) }));
    await later(60_000);
    expect(host.textContent).toContain('exactLocation.active');
    expect(revoke).not.toHaveBeenCalled();
});
