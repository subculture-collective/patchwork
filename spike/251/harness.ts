// Throwaway harness for issue #251. It runs Patchwork's real signaling service
// and HTTP handler with a fake database, and drives the real web component in
// a headless browser. A native test controls it over /spike/*.
// Evidence keeps candidate types and SDP attribute names, never addresses.
import { createHmac, randomBytes, randomUUID } from 'node:crypto';
import { appendFileSync } from 'node:fs';
import { createServer, type IncomingMessage } from 'node:http';
import { createRequire } from 'node:module';
import type { Pool } from 'pg';
import { ExactLocationSignalService } from '../../services/api/src/exact-location-signal-service.js';
import { createExactLocationSignalHandler } from '../../services/api/src/http/exact-location-signal-handler.js';

const { chromium, firefox } = createRequire(
    new URL('../../apps/web/package.json', import.meta.url),
)('@playwright/test');

const port = 47251;
const web = 'http://localhost:5173';
const turnUrl = process.env.SPIKE_TURN_URL;
const turnSecret = process.env.SPIKE_TURN_SECRET;
const evidenceFile = process.env.SPIKE_EVIDENCE ?? 'spike-evidence.jsonl';

interface Scenario {
    name: string;
    webRole: 'offerer' | 'answerer';
    transport: 'direct' | 'relay' | 'relay-expired';
    browser: 'chromium' | 'chromium-mdns' | 'firefox';
    webProof: 'good' | 'wrong';
    page?: any;
    context?: any;
    signals: string[];
    ice?: unknown;
}
const scenarios = new Map<string, Scenario>();
const did = (role: string) => `did:example:spike-${role}`;
const actorOf = (scenario: Scenario, actor: string) =>
    (actor === 'web') === (scenario.webRole === 'offerer') ? 'requester' : 'helper';

const pool = {
    query: async (text: string, values: unknown[]) =>
        /FROM coordination_connections/.test(text) && scenarios.has(String(values[0])) ?
            {
                rowCount: 1,
                rows: [
                    {
                        connection_id: values[0],
                        request_uri: 'at://did:example:spike/app.patchwork.aid.post/1',
                        requester_did: did('requester'),
                        helper_did: did('helper'),
                        status: 'active',
                    },
                ],
            }
        :   { rowCount: 0, rows: [] },
} as unknown as Pool;
const service = new ExactLocationSignalService(pool);

// The shape proposed for #253: coturn-style time-limited credentials.
const iceFor = (scenario: Scenario) => {
    if (scenario.transport === 'direct') return {};
    if (!turnUrl || !turnSecret) throw new Error('No relay configured');
    const lifetime = scenario.transport === 'relay-expired' ? -60 : 600;
    const username = `${Math.floor(Date.now() / 1000) + lifetime}:${randomBytes(8).toString('hex')}`;
    return {
        iceServers: [
            {
                urls: [turnUrl],
                username,
                credential: createHmac('sha1', turnSecret).update(username).digest('base64'),
            },
        ],
        iceTransportPolicy: 'relay',
    };
};

const describe = (signal: any): string => {
    if (signal.kind === 'description') {
        const names = signal.payload.sdp
            .split('\r\n')
            .filter(Boolean)
            .map((line: string) =>
                /^a=(setup|sctp-port|max-message-size|ice-options|mid|group|extmap-allow-mixed)/.test(line) ||
                line.startsWith('m=') ?
                    line.replace(/^m=application \d+/, 'm=application PORT')
                :   line.replace(/^(a=fingerprint:\S+) .*/, '$1').replace(/^(a=[a-z-]+):(?!sha).*/, '$1').replace(/^([^a]=).*/, '$1'),
            );
        return `${signal.payload.type}: ${names.join(' | ')}`;
    }
    if (signal.kind !== 'candidate') return signal.kind;
    const parts = signal.payload.candidate.split(' ');
    if (parts.length < 8) return 'candidate: EMPTY';
    const address = parts[4];
    const kind =
        address.endsWith('.local') ? 'mdns-name'
        : address.includes(':') ? 'ipv6'
        : 'ipv4';
    const ufrag = signal.payload.usernameFragment === null ? 'null' : 'set';
    // raddr is where a relay candidate could give away the sender's own address.
    const related = parts.includes('raddr') ? parts[parts.indexOf('raddr') + 1] : undefined;
    const raddr =
        related === undefined ? 'absent'
        : /^(0\.0\.0\.0|::)$/.test(related) ? 'blank'
        : 'REAL';
    return `candidate: ${parts[2]} typ=${parts[7]} address=${kind} raddr=${raddr} usernameFragment=${ufrag}`;
};

const browsers = new Map<string, Promise<any>>();
const browserFor = (kind: Scenario['browser']) => {
    let browser = browsers.get(kind);
    if (!browser) {
        browser =
            kind === 'firefox' ?
                firefox.launch({
                    executablePath: process.env.SPIKE_FIREFOX,
                    firefoxUserPrefs: { 'media.peerconnection.ice.obfuscate_host_addresses': false },
                })
            :   chromium.launch({
                    executablePath: process.env.SPIKE_CHROMIUM,
                    args: kind === 'chromium' ? ['--disable-features=WebRtcHideLocalIpsWithMdns'] : [],
                });
        browsers.set(kind, browser!);
    }
    return browser!;
};

const openWeb = async (id: string, scenario: Scenario) => {
    const browser = await browserFor(scenario.browser);
    scenario.context = await browser.newContext({
        extraHTTPHeaders: { 'x-spike-actor': `web:${id}` },
        geolocation: { latitude: 1.25, longitude: -31.5 },
        permissions: ['geolocation'],
        locale: 'en-US',
    });
    const page = (scenario.page = await scenario.context.newPage());
    page.on('console', (message: any) => message.text().startsWith('SPIKE') && console.log(scenario.name, message.text()));
    await page.addInitScript(() => {
        const add = RTCPeerConnection.prototype.addIceCandidate;
        RTCPeerConnection.prototype.addIceCandidate = function (this: RTCPeerConnection, ...args: any[]) {
            return (add as any).apply(this, args).catch((error: Error) => {
                console.log(`SPIKE addIceCandidate ${error.name}: ${error.message}`);
                throw error;
            });
        } as any;
        const Original = window.RTCPeerConnection;
        (window as any).peers = [];
        window.RTCPeerConnection = class extends Original {
            constructor(configuration?: RTCConfiguration) {
                super(configuration);
                (window as any).peers.push(this);
                console.log(`SPIKE new peer ${(window as any).peers.length}`);
                this.addEventListener('connectionstatechange', () => console.log(`SPIKE state ${this.connectionState}`));
                this.addEventListener('icecandidateerror', (event: any) => console.log(`SPIKE candidate error ${event.errorCode}`));
            }
        } as typeof RTCPeerConnection;
    });
    await page.goto(`${web}/spike-251.html?connectionId=${id}`);
    await page.getByRole('button', { name: 'Start private location sharing' }).click();
};

const webState = async (scenario: Scenario) => {
    const text: string = await scenario.page.locator('#root').innerText();
    const stats = await scenario.page.evaluate(async () => {
        const peer = (window as any).peers.at(-1) as RTCPeerConnection | undefined;
        if (!peer) return null;
        const report = await peer.getStats();
        let result: unknown = null;
        report.forEach((entry: any) => {
            if (entry.type === 'candidate-pair' && entry.nominated && entry.state === 'succeeded') {
                const local: any = report.get(entry.localCandidateId);
                const remote: any = report.get(entry.remoteCandidateId);
                const transport: any = entry.transportId && report.get(entry.transportId);
                result = {
                    local: local?.candidateType,
                    remote: remote?.candidateType,
                    protocol: local?.protocol,
                    relayProtocol: local?.relayProtocol,
                    tls: transport?.tlsVersion,
                    cipher: transport?.dtlsCipher,
                };
            }
        });
        return result;
    });
    return { text, stats };
};

const readBody = async (request: IncomingMessage) => {
    let body = '';
    for await (const chunk of request) body += chunk;
    return body ? JSON.parse(body) : {};
};

const actor = (request: IncomingMessage) => {
    const [who, id] = String(request.headers['x-spike-actor'] ?? '').split(':');
    const scenario = scenarios.get(id ?? '');
    if (!scenario) throw new Error('Unknown spike actor');
    return { who: who!, scenario, did: did(actorOf(scenario, who!)) };
};

const handler = createExactLocationSignalHandler({
    // The real service, plus the relay settings and the deliberate wrong proof.
    service: {
        consent: async (from: string, body: any) => decorate(from, body.connectionId, await service.consent(from, body)),
        state: async (from: string, id: string, after: number) => decorate(from, id, await service.state(from, id, after)),
        signal: async (from: string, body: any) => {
            const scenario = scenarios.get(body.connectionId)!;
            const who = from === did(actorOf(scenario, 'web')) ? 'web' : 'native';
            const result = await service.signal(from, body).catch(error => {
                console.log(`REFUSED ${scenario.name}: ${who} ${body.kind} ${body.payload?.type ?? ''} ${error.code ?? error.message}; before: ${scenario.signals.map(line => line.slice(0, 40)).join(' / ')}`);
                throw error;
            });
            scenario.signals.push(`${who} ${describe(body)}`);
            return result;
        },
        revoke: (from: string, body: unknown) => service.revoke(from, body),
    } as unknown as ExactLocationSignalService,
    authenticate: async request => ({ principal: { did: actor(request).did } }) as any,
});
const decorate = (from: string, id: string, state: any) => {
    const scenario = scenarios.get(id)!;
    if (state.session?.participantProof) {
        scenario.ice ??= iceFor(scenario);
        Object.assign(state.session, scenario.ice);
        if (scenario.webProof === 'wrong' && from === did(actorOf(scenario, 'web'))) {
            state.session.participantProof = randomBytes(32).toString('base64url');
        }
    }
    return state;
};

createServer((request, response) => {
    const url = new URL(request.url ?? '/', 'http://localhost');
    if (url.pathname === '/location/signal') {
        const started = Date.now();
        const from = String(request.headers['x-spike-actor']).split(':')[0];
        response.on('close', () => console.log(`signal from ${from} port ${request.socket.remotePort} at ${started}: ${response.statusCode}, finished=${response.writableFinished}, ${Date.now() - started} ms`));
    }
    if (handler(request, response, url)) return;
    void (async () => {
        const body = await readBody(request);
        const scenario = scenarios.get(body.connectionId);
        let result: unknown;
        if (url.pathname === '/spike/health') result = { ok: true };
        else if (url.pathname === '/spike/scenario') {
            const id = randomUUID();
            const created: Scenario = { ...body, signals: [] };
            scenarios.set(id, created);
            await openWeb(id, created);
            result = { connectionId: id };
        } else if (url.pathname === '/spike/web') result = await webState(scenario!);
        else if (url.pathname === '/spike/share') {
            await scenario!.page.getByRole('button', { name: 'Share my current location' }).click();
            result = { ok: true };
        } else if (url.pathname === '/spike/finish') {
            const line = JSON.stringify({
                platform: body.platform,
                scenario: scenario!.name,
                outcome: body.outcome,
                web: await webState(scenario!).catch(() => null),
                signals: scenario!.signals,
            });
            appendFileSync(evidenceFile, `${line}\n`);
            await scenario!.context.close();
            result = { ok: true };
        } else {
            response.statusCode = 404;
            result = { error: 'not found' };
        }
        response.setHeader('content-type', 'application/json');
        response.end(JSON.stringify(result));
    })().catch(error => {
        console.error(String(error).split('\n')[0]);
        response.statusCode = 500;
        response.end(JSON.stringify({ error: String(error).slice(0, 300) }));
    });
}).listen(port, '127.0.0.1', () => console.log(`spike harness on ${port}`));
