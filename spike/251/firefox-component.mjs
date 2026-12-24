// Which part of the harness's page setup stops Firefox from gathering?
import { createRequire } from 'node:module';
const { firefox } = createRequire(new URL('../../apps/web/package.json', import.meta.url))('@playwright/test');
const subclass = () => { const O = window.RTCPeerConnection; window.RTCPeerConnection = class extends O { constructor(c) { super(c); } }; };
for (const obfuscate of [true, false]) {
    const browser = await firefox.launch({ executablePath: process.env.SPIKE_FIREFOX, firefoxUserPrefs: { 'media.peerconnection.ice.obfuscate_host_addresses': obfuscate } });
    for (const [name, options, script, config] of [
        ['plain', {}, null, { iceServers: [] }],
        ['policy all', {}, null, { iceServers: [], iceTransportPolicy: 'all' }],
        ['geolocation', { geolocation: { latitude: 1.25, longitude: -31.5 }, permissions: ['geolocation'] }, null, { iceServers: [] }],
        ['subclass', {}, subclass, { iceServers: [] }],
    ]) {
        const context = await browser.newContext(options); if (script) await context.addInitScript(script);
        const page = await context.newPage(); await page.goto('about:blank');
        console.log(obfuscate, name, JSON.stringify(await page.evaluate(async config => {
            const log = [], a = new RTCPeerConnection(config);
            a.onicecandidate = e => log.push(e.candidate ? e.candidate.candidate ? 'host' : 'empty' : 'null');
            a.createDataChannel('x', { ordered: true }); const offer = await a.createOffer(); await a.setLocalDescription(offer);
            await new Promise(r => setTimeout(r, 2000)); return log;
        }, config)));
    }
    await browser.close();
}
