// Checks the harness itself with two copies of the web component.
import { createRequire } from 'node:module';
const { chromium } = createRequire(new URL('../../apps/web/package.json', import.meta.url))('@playwright/test');
const call = async (path, body) => {
    const response = await fetch(`http://127.0.0.1:47251/spike/${path}`, { method: 'POST', body: JSON.stringify(body) });
    const value = await response.json();
    if (!response.ok) throw new Error(JSON.stringify(value));
    return value;
};
const browser = await chromium.launch({ executablePath: process.env.SPIKE_CHROMIUM, args: ['--disable-features=WebRtcHideLocalIpsWithMdns'] });
for (const [name, extra] of [
    ['web-web direct', { transport: 'direct', browser: 'chromium' }],
    ['web-web mdns', { transport: 'direct', browser: 'chromium-mdns' }],
    ['web-web wrong proof', { transport: 'direct', browser: 'chromium', webProof: 'wrong' }],
    ...(process.env.SPIKE_RELAY ? [['web-web relay', { transport: 'relay', browser: 'chromium' }],
        ['web-web expired relay', { transport: 'relay-expired', browser: 'chromium' }]] : []),
]) {
    const { connectionId } = await call('scenario', { name, webRole: 'offerer', webProof: 'good', ...extra });
    const page = await (await browser.newContext({ extraHTTPHeaders: { 'x-spike-actor': `native:${connectionId}` } })).newPage();
    await page.goto(`http://localhost:5173/spike-251.html?connectionId=${connectionId}`);
    await page.getByRole('button', { name: 'Start private location sharing' }).click();
    const outcome = await page.waitForFunction(
        () => /channel active|invalid data|interrupted|could not|failed/i.exec(document.body.innerText)?.[0],
        null, { timeout: 60_000 }).then(handle => handle.jsonValue(), () => 'timeout');
    await page.waitForTimeout(500);
    const web = await call('web', { connectionId });
    console.log(name, '=>', outcome, '| other side:', web.text.split('\n')[2]?.slice(0, 80), JSON.stringify(web.stats));
    await call('finish', { connectionId, platform: 'web', outcome });
}
await browser.close();
