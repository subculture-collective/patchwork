import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page, type Route } from '@playwright/test';

const uri = 'at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/food-1';
const token = 'a1'.repeat(32);
const details = { name: 'Example pantry', openHours: 'Contact the provider for hours.', eligibilityNotes: 'Bring a bag.', url: 'https://example.org/pantry', phone: '312-555-0100', streetAddress: '100 Public Street, Chicago' };
const correction = { id: '64fd03ef-189d-4fba-8d56-be571342ff46', resource_uri: uri, explanation: '', response: null, revision: 1, status: 'pending', provider_answer: { patch: { openHours: 'Tuesdays 9 to 12' } } };
const listing = { uri, authorDid: 'did:plc:source', name: details.name, category: 'food-bank', serviceArea: 'Chicago, IL 60608', status: 'unverified', operationalStatus: 'unknown', recordOrigin: 'sourced-public', contact: { url: details.url, phone: details.phone }, openHours: details.openHours, eligibilityNotes: details.eligibilityNotes, createdAt: '2026-12-01T00:00:00.000Z', updatedAt: '2026-12-01T00:00:00.000Z', publicListing: { sourceName: 'Example source', sourceUrl: 'https://example.org', sourceRetrievedAt: '2026-12-06T12:00:00Z', claimStatus: 'unclaimed', providerConfirmedAt: '2026-12-20T18:00:00Z' } };
const signedIn = (role?: string) => ({ session: { did: 'did:plc:reviewer', handle: 'reviewer.test', expiresAt: '2099-01-01T00:00:00.000Z', ...(role ? { role } : {}) } });

type Call = { path: string; method: string; body: Record<string, unknown> };
/** Answers API calls by "METHOD /path", and records them. */
const mockApi = async (page: Page, answers: Record<string, (call: Call) => unknown>, session?: unknown) => {
    const calls: Call[] = [];
    await page.route('**/api/**', (route: Route) => {
        const request = route.request();
        const call = { path: new URL(request.url()).pathname.replace(/^\/api/, ''), method: request.method(), body: request.postDataJSON() as Record<string, unknown> };
        calls.push(call);
        const answer = answers[`${call.method} ${call.path}`];
        if (answer) {
            const json = answer(call) as { status?: number };
            return route.fulfill({ status: typeof json.status === 'number' ? json.status : 200, json });
        }
        if (call.path === '/auth/session' && session) return route.fulfill({ json: session });
        if (call.path === '/account/onboarding') return route.fulfill({ json: { policyVersion: '2026-07-28', requiredDocuments: [], consentRequired: false, acceptedAt: '2026-07-28T12:00:00.000Z' } });
        if (call.path.startsWith('/query/directory')) return route.fulfill({ json: { results: [listing], total: 1, page: 1, pageSize: 20, hasNextPage: false } });
        return route.fulfill({ status: 401, json: { error: { code: 'AUTHENTICATION_REQUIRED', message: 'Sign in.' } } });
    });
    return calls;
};
const refused = (status: number, code: string) => ({ status, error: { code, message: 'Refused.' } });

test('a provider confirms an unchanged listing without an account', async ({ page }) => {
    let confirmedAt: string | null = null;
    const calls = await mockApi(page, {
        'POST /resource-corrections/links/open': () => ({ resourceUri: uri, details, confirmedAt, correction: null }),
        'POST /resource-corrections/links/answer': () => { confirmedAt = '2026-12-23T12:00:00Z'; return { result: 'confirmed' }; },
    });
    const urls: string[] = [];
    page.on('request', request => urls.push(request.url()));
    await page.setViewportSize({ width: 390, height: 844 });
    await page.goto(`/confirm-listing#token=${token}`);
    await expect(page.getByRole('heading', { level: 1, name: 'Is this right for Example pantry?' })).toBeVisible();
    await expect(page).toHaveTitle('Check your listing · Patchwork');
    await expect(page.locator('meta[name="robots"]')).toHaveAttribute('content', /noindex/);
    await expect(page.getByText('Address shown: 100 Public Street, Chicago.')).toBeVisible();
    expect((await new AxeBuilder({ page }).analyze()).violations).toEqual([]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await page.getByRole('button', { name: 'Send', exact: true }).click();
    await expect(page.getByText('Thank you. The listing now says that you confirmed it today.')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Send', exact: true })).toHaveCount(0);
    const { streetAddress: _, ...sent } = details;
    expect(calls.find(call => call.path.endsWith('/answer'))!.body).toEqual({ token, seen: details, details: sent });
    expect(urls.filter(url => url.includes(token) && !url.includes('#'))).toEqual([]);
    expect(new URL(page.url()).search).toBe('');

    // The link still works, in case something turns out to be wrong.
    await page.reload();
    await expect(page.getByText('You confirmed these details on Dec 23, 2026.')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Send', exact: true })).toBeVisible();
});

test('a provider sends changes, keeps them through a failure, and answers the reviewer', async ({ page }) => {
    let failures = ['LISTING_CHANGED', 'UNAVAILABLE'];
    let current: Record<string, unknown> | null = null;
    const calls = await mockApi(page, {
        'POST /resource-corrections/links/open': () => ({ resourceUri: uri, details, confirmedAt: null, correction: current }),
        'POST /resource-corrections/links/answer': () => {
            const failure = failures.pop();
            if (failure) return refused(failure === 'LISTING_CHANGED' ? 409 : 503, failure);
            current = correction;
            return { result: 'sent' };
        },
        'POST /resource-corrections/respond': () => { current = { ...correction, revision: 3 }; return { updated: true }; },
    });
    await page.goto(`/confirm-listing#token=${token}`);
    await page.getByLabel('When people can come').fill('Tuesdays 9 to 12');
    await page.getByLabel('Phone (optional)').fill('');
    await page.getByLabel('Anything else we should know? (optional)').fill('We moved last week.');
    const send = page.getByRole('button', { name: 'Send', exact: true });
    await send.click();
    await expect(page.getByText('Your answer could not be sent.')).toBeVisible();
    await expect(page.getByLabel('When people can come')).toHaveValue('Tuesdays 9 to 12');
    await send.click();
    await expect(page.getByText('The listing changed while this page was open.')).toBeVisible();
    await send.click();
    await expect(page.getByText('Thank you. A reviewer will check your changes before they appear.')).toBeVisible();
    await expect(page.getByText('Awaiting review')).toBeVisible();
    await expect(page.getByText('Published hours: Tuesdays 9 to 12')).toBeVisible();
    expect(calls.filter(call => call.path.endsWith('/answer')).at(-1)!.body).toMatchObject({ note: 'We moved last week.', details: { openHours: 'Tuesdays 9 to 12', phone: '' } });

    current = { ...correction, status: 'needs-information', revision: 2, response: 'What is your new address?' };
    await page.reload();
    await expect(page.getByText('What is your new address?')).toBeVisible();
    await page.getByLabel('Additional information requested by the reviewer').fill('We are now at 5 Other Street.');
    await page.getByRole('button', { name: 'Send additional information' }).click();
    await expect(page.getByText('Awaiting review')).toBeVisible();
    expect(calls.find(call => call.path.endsWith('/respond'))!.body).toMatchObject({ receipt: token, revision: 2, explanation: 'We are now at 5 Other Street.' });
});

test('a broken or expired link says so', async ({ page }) => {
    const calls = await mockApi(page, { 'POST /resource-corrections/links/open': () => refused(404, 'LINK_UNAVAILABLE') });
    for (const hash of [`#token=${token}`, '#token=short', '']) {
        await page.goto('about:blank');
        await page.goto(`/confirm-listing${hash}`);
        await expect(page.getByRole('alert')).toContainText('This link does not work.');
        await expect(page.getByRole('button', { name: 'Send', exact: true })).toHaveCount(0);
    }
    expect(calls.filter(call => call.path.endsWith('/open')).every(call => call.body.token === token)).toBe(true);
});

test('a moderator makes and withdraws a link from the listing', async ({ page, context }) => {
    await context.grantPermissions(['clipboard-read', 'clipboard-write']);
    const links: Record<string, unknown>[] = [];
    const calls = await mockApi(page, {
        'GET /resource-corrections/links': () => ({ links }),
        'POST /resource-corrections/links': ({ body }) => { links.push({ id: 'link-1', recipient: body.recipient, recipientUrl: body.recipientUrl, createdAt: '2026-12-23T12:00:00Z', expiresAt: '2027-01-22T12:00:00Z', status: 'waiting' }); return { id: 'link-1', token, expiresAt: '2027-01-22T12:00:00Z' }; },
        'POST /resource-corrections/links/revoke': () => { links[0]!.status = 'revoked'; return { revoked: true }; },
    }, signedIn('moderator'));
    await page.goto('/places/food-1');
    await expect(page.getByText('The provider confirmed these details on Dec 20, 2026.')).toBeVisible();
    await page.getByText('Ask the provider to check this listing').click();
    await page.getByLabel('Email or phone you will send it to').fill('office@example.org');
    await page.getByLabel('Public page that shows this contact').fill('https://example.org/contact');
    await page.getByRole('button', { name: 'Make link' }).click();
    const link = new URL(`/confirm-listing#token=${token}`, page.url()).href;
    await expect(page.getByLabel('Link for the provider. It is shown only now.')).toHaveValue(link);
    await page.getByRole('button', { name: 'Copy link' }).click();
    await expect(page.getByText('Link copied', { exact: true })).toBeVisible();
    expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(link);
    await expect(page.getByText('office@example.org · No answer yet')).toBeVisible();
    expect((await new AxeBuilder({ page }).analyze()).violations).toEqual([]);
    await page.getByRole('button', { name: 'Withdraw link' }).click();
    await expect(page.getByText('office@example.org · Withdrawn')).toBeVisible();
    expect(calls.find(call => call.path.endsWith('/links') && call.method === 'POST')!.body).toEqual({ resourceUri: uri, recipient: 'office@example.org', recipientUrl: 'https://example.org/contact' });
});

test('people who do not moderate are not offered a link', async ({ page }) => {
    await mockApi(page, {}, signedIn());
    await page.goto('/places/food-1');
    await expect(page.getByText('Report incorrect listing information')).toBeVisible();
    await expect(page.getByText('Ask the provider to check this listing')).toHaveCount(0);
});

test('a reviewer applies what a provider sent, and can edit it first', async ({ page }) => {
    const patch = { openHours: 'Tuesdays 9 to 12', contact: { url: 'https://example.org/new' } };
    const calls = await mockApi(page, {
        'GET /organizations': () => ({ organizations: [] }),
        'GET /organizations/resource-claims': () => ({ claims: [], reviewer: true }),
        'GET /resource-corrections/review': () => ({ page: 1, hasNextPage: false, items: [{ ...correction, provider_answer: { patch }, provider_link: { recipient: 'office@example.org', recipientUrl: 'https://example.org/contact' } }] }),
        'POST /resource-corrections/review': () => ({ updated: true }),
    }, signedIn('moderator'));
    await page.goto('/organizations');
    await page.getByRole('button', { name: 'View resource claims', exact: true }).click();
    await expect(page.getByText('Sent through the link made for office@example.org.')).toBeVisible();
    await expect(page.getByText('Phone: (removed)')).toBeVisible();
    await page.getByLabel('Review decision').selectOption('applied');
    await page.getByLabel('Response visible to the person who submitted this correction').fill('Thank you, updated.');
    await page.getByRole('button', { name: 'Load current listing before applying' }).click();
    await page.getByLabel('Published hours').fill('Tuesdays 9 am to noon');
    await page.getByRole('button', { name: 'Save correction decision' }).click();
    await expect.poll(() => calls.find(call => call.path === '/resource-corrections/review' && call.method === 'POST')?.body).toEqual({
        id: correction.id, revision: 1, action: 'applied', response: 'Thank you, updated.', expectedUpdatedAt: listing.updatedAt,
        patch: { openHours: 'Tuesdays 9 am to noon', contact: { url: 'https://example.org/new' } },
    });
});
