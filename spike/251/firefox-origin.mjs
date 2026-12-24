// Does Firefox gather candidates when the page itself comes from loopback?
import { createRequire } from 'node:module';
const { firefox } = createRequire(new URL('../../apps/web/package.json', import.meta.url))('@playwright/test');
const browser = await firefox.launch({ executablePath: process.env.SPIKE_FIREFOX });
for (const [name, url] of [['blank page', 'about:blank'], ['page from loopback', 'http://localhost:47261/'], ['page from another address', process.env.OTHER]]) {
    const page = await browser.newPage();
    await page.goto(url);
    console.log(name, JSON.stringify(await page.evaluate(async () => {
        const log = [], a = new RTCPeerConnection();
        a.onicecandidate = e => log.push(e.candidate ? e.candidate.candidate ? 'host' : 'empty' : 'null');
        a.createDataChannel('x'); await a.setLocalDescription(await a.createOffer());
        await new Promise(r => setTimeout(r, 3000)); return log;
    })));
}
await browser.close();
