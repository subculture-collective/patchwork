// Two plain peers in one Firefox page; how signals are timed is the only variable.
import { createRequire } from 'node:module';
const { firefox } = createRequire(new URL('../../apps/web/package.json', import.meta.url))('@playwright/test');
for (const obfuscate of [true, false]) {
    const browser = await firefox.launch({ executablePath: process.env.SPIKE_FIREFOX, firefoxUserPrefs: { 'media.peerconnection.ice.obfuscate_host_addresses': obfuscate } });
    const page = await browser.newPage();
    for (const delay of [0, 500, 3000]) console.log(`obfuscate=${obfuscate} candidates delayed ${delay} ms:`, JSON.stringify(await page.evaluate(async delay => {
        const a = new RTCPeerConnection({ iceServers: [] }), b = new RTCPeerConnection({ iceServers: [] });
        const log = [], start = performance.now(), at = text => log.push(`${Math.round(performance.now() - start)} ${text}`);
        const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
        const queue = { a: [], b: [] };
        a.onicecandidate = e => { at(`a cand ${e.candidate ? e.candidate.candidate === '' ? 'empty' : 'host' : 'null'}`); if (e.candidate) queue.a.push(e.candidate); };
        b.onicecandidate = e => { if (e.candidate) queue.b.push(e.candidate); };
        a.onconnectionstatechange = () => at(`a ${a.connectionState}`);
        const channel = a.createDataChannel('exact-location'); channel.onopen = () => at('OPEN');
        await a.setLocalDescription(await a.createOffer()); await wait(delay ? 500 : 0);
        await b.setRemoteDescription(a.localDescription); await b.setLocalDescription(await b.createAnswer()); await wait(delay ? 500 : 0);
        await a.setRemoteDescription(b.localDescription); at('a has answer');
        await wait(delay);
        for (const c of queue.b) await a.addIceCandidate(c); for (const c of queue.a) await b.addIceCandidate(c); at('candidates added');
        await wait(4000); return log;
    }, delay)));
    await browser.close();
}
