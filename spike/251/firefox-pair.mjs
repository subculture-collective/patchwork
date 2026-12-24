// The real web component in Firefox (offers) and Chromium (answers). Prints the first error.
import { createRequire } from 'node:module';
const { chromium } = createRequire(new URL('../../apps/web/package.json', import.meta.url))('@playwright/test');
const call = async (path, body) => (await fetch(`http://127.0.0.1:47251/spike/${path}`, { method: 'POST', body: JSON.stringify(body) })).json();
const browser = await chromium.launch({ executablePath: process.env.SPIKE_CHROMIUM, args: ['--disable-features=WebRtcHideLocalIpsWithMdns'] });
for (const transport of ['direct', 'relay']) for (const kind of ['chromium', 'firefox']) {
    const { connectionId, error } = await call('scenario', { name: `${kind} ${transport}`, webRole: 'offerer', webProof: 'good', transport, browser: kind });
    if (error) { console.log(error); continue; }
    const page = await (await browser.newContext({ extraHTTPHeaders: { 'x-spike-actor': `native:${connectionId}` } })).newPage();
    await page.goto(`http://localhost:5173/spike-251.html?connectionId=${connectionId}`);
    await page.getByRole('button', { name: 'Start private location sharing' }).click();
    await page.waitForTimeout(12000);
    const web = await call('web', { connectionId });
    console.log(`${kind} ${transport}:`, web.text.split('\n').slice(-4).join(' | ').slice(0, 300), JSON.stringify(web.stats));
    await call('finish', { connectionId, platform: 'web', outcome: 'pair' });
}
await browser.close();
