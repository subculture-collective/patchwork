// Which candidate shapes does each browser accept? Documentation addresses only.
import { createRequire } from 'node:module';
const { chromium, firefox } = createRequire(new URL('../../apps/web/package.json', import.meta.url))('@playwright/test');
for (const [name, launch] of [['firefox', () => firefox.launch({ executablePath: process.env.SPIKE_FIREFOX })], ['chromium', () => chromium.launch({ executablePath: process.env.SPIKE_CHROMIUM })]]) {
    const browser = await launch();
    const page = await browser.newPage();
    await page.goto('http://localhost:5173/spike-251.html?connectionId=x').catch(() => page.goto('about:blank'));
    console.log(name, browser.version(), JSON.stringify(await page.evaluate(async () => {
        const out = {};
        const a = new RTCPeerConnection(), b = new RTCPeerConnection();
        const own = [];
        a.onicecandidate = event => own.push(event.candidate ? (event.candidate.candidate === '' ? 'EMPTY STRING' : 'candidate') : 'null');
        a.createDataChannel('exact-location', { ordered: true });
        await a.setLocalDescription(await a.createOffer());
        await b.setRemoteDescription(a.localDescription);
        await b.setLocalDescription(await b.createAnswer());
        await a.setRemoteDescription(b.localDescription);
        const ufrag = /a=ice-ufrag:(\S+)/.exec(b.localDescription.sdp)[1];
        const line = extra => `candidate:1 1 udp 2122260223 192.0.2.10 50000 typ host generation 0${extra}`;
        for (const [key, value] of Object.entries({
            'ufrag null': { candidate: line(''), usernameFragment: null },
            'ufrag null, native attributes': { candidate: line(` ufrag ${ufrag} network-id 1 network-cost 50`), usernameFragment: null },
            'ufrag right': { candidate: line(''), usernameFragment: ufrag },
            'ufrag wrong': { candidate: line(''), usernameFragment: 'other' },
            'relay blank raddr': { candidate: `candidate:1 1 udp 41885439 192.0.2.10 50000 typ relay raddr 0.0.0.0 rport 0 generation 0 ufrag ${ufrag} network-id 1`, usernameFragment: null },
            'relay raddr ::': { candidate: 'candidate:1 1 udp 41885439 192.0.2.10 50000 typ relay raddr :: rport 0 generation 0', usernameFragment: null },
            'empty': { candidate: '', usernameFragment: null },
        })) out[key] = await a.addIceCandidate({ sdpMid: '0', sdpMLineIndex: 0, ...value }).then(() => 'ok', error => `${error.name}: ${error.message}`);
        await new Promise(resolve => setTimeout(resolve, 1500));
        return { ...out, 'own events': own, state: a.connectionState };
    }), null, 1));
    await browser.close();
}
