import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';

const publicUri = 'at://did:plc:patchwork-public-catalog/app.patchwork.directory.resource/food-1';
const providerUri = 'at://did:plc:provider/app.patchwork.directory.resource/office';
const listing = (uri: string) => ({ uri, authorDid: 'did:plc:source', name: 'Example pantry', category: 'food-bank', serviceArea: 'Chicago, IL 60608', status: 'unverified', operationalStatus: 'unknown', recordOrigin: 'sourced-public', approximateGeo: { latitude: 41.85, longitude: -87.67, precisionKm: 1 }, contact: { url: 'https://example.org/pantry', phone: '312-555-0100' }, openHours: 'Tuesday 9 to 12', eligibilityNotes: 'Bring a bag.', createdAt: '2026-12-01T00:00:00Z', updatedAt: '2026-12-01T00:00:00Z', publicListing: { sourceName: 'Example source', sourceUrl: 'https://example.org', sourceRetrievedAt: '2026-12-06T12:00:00Z', claimStatus: 'unclaimed' }, exactPublicAddress: { streetAddress: '100 Public Street, Chicago', latitude: 41.85, longitude: -87.67, kind: 'sourced-public-resource', sourceExpiresAt: '2099-01-01T00:00:00Z' } });
const mockApi = (page: Page, uri: string, record: Record<string, unknown> = listing(uri)) => page.route('**/api/**', route => {
    const { pathname } = new URL(route.request().url());
    if (pathname.endsWith('/query/directory') || pathname.endsWith('/query/directory-resource')) return route.fulfill({ json: { results: [record], total: 1, page: 1, pageSize: 20, hasNextPage: false } });
    return route.fulfill({ status: 401, json: { error: { code: 'AUTHENTICATION_REQUIRED', message: 'Sign in.' } } });
});
const copied = (page: Page) => page.evaluate(() => navigator.clipboard.readText());

test.beforeEach(async ({ context }) => { await context.grantPermissions(['clipboard-read', 'clipboard-write']); });

test('a listing has a page of its own to share and print', async ({ page }) => {
    await mockApi(page, publicUri);
    await page.setViewportSize({ width: 390, height: 844 });
    await page.addInitScript(() => { window.print = () => { document.body.dataset.printed = 'yes'; }; });
    await page.goto('/places/food-1');
    await expect(page.getByRole('heading', { level: 1, name: 'Example pantry' })).toBeVisible();
    await expect(page).toHaveTitle('Example pantry · Patchwork');
    await expect(page.getByText('Source: Example source, checked Dec 6, 2026.')).toBeVisible();
    await page.getByRole('button', { name: 'Share', exact: true }).click();
    await expect(page.getByText('Link copied', { exact: true })).toBeVisible();
    expect(await copied(page)).toBe(new URL('/places/food-1', page.url()).href);
    expect((await new AxeBuilder({ page }).analyze()).violations).toEqual([]);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await page.getByRole('button', { name: 'Print', exact: true }).click();
    await expect(page.locator('body')).toHaveAttribute('data-printed', 'yes');

    await page.emulateMedia({ media: 'print' });
    for (const text of ['Example pantry', '100 Public Street, Chicago', 'Tuesday 9 to 12', 'Bring a bag.', '312-555-0100', 'https://example.org/pantry']) await expect(page.getByText(text, { exact: true })).toBeVisible();
    await expect(page.getByRole('button')).toHaveCount(0);
    await expect(page.getByRole('navigation')).toHaveCount(0);
});

test.describe('in a US timezone', () => {
    test.use({ timezoneId: 'America/Chicago' });
    for (const [language, category, source] of [
        ['en', 'Library · Chicago, IL 60608', 'Source: Example source, checked Nov 10, 2026.'],
        ['es', 'Biblioteca · Chicago, IL 60608', 'Fuente: Example source, consultada el 10 nov 2026.'],
    ] as const) test(`a library names its category and the day its source was checked (${language})`, async ({ page }) => {
        const record = listing(publicUri);
        await mockApi(page, publicUri, { ...record, category: 'library', publicListing: { ...record.publicListing, sourceRetrievedAt: '2026-11-10T00:00:00Z' } });
        await page.addInitScript(locale => localStorage.setItem('patchwork-locale', locale), language);
        await page.goto('/places/food-1');
        await expect(page.getByText(category, { exact: true })).toBeVisible();
        await expect(page.getByText(source)).toBeVisible();
    });
});

test('leaving a listing page and coming back keeps its address', async ({ page }) => {
    await mockApi(page, publicUri);
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/places/food-1');
    await page.getByRole('navigation').getByRole('link', { name: 'Resources', exact: true }).first().click();
    await expect(page).toHaveURL(/\/resources/);
    await page.goBack();
    await expect(page).toHaveURL(/\/places\/food-1$/);
    await expect(page.getByRole('heading', { level: 1, name: 'Example pantry' })).toBeVisible();
});

test('sharing from a search leaves the search and area out of the link', async ({ page }) => {
    await mockApi(page, publicUri);
    await page.goto('/map?zip=60608&q=pantry');
    await page.locator('.pw-explorer__result').click();
    const detail = page.getByRole('dialog');
    await expect(detail.getByRole('link', { name: 'Open page to print' })).toHaveAttribute('href', '/places/food-1');
    await detail.getByRole('button', { name: 'Share', exact: true }).click();
    await expect(detail.getByText('Link copied', { exact: true })).toBeVisible();
    expect(await copied(page)).toBe(new URL('/places/food-1', page.url()).href);
});

test('a listing published by its provider is shared through the directory', async ({ page }) => {
    await mockApi(page, providerUri);
    await page.goto('/map?zip=60608');
    await page.locator('.pw-explorer__result').click();
    const detail = page.getByRole('dialog');
    await detail.getByRole('button', { name: 'Share', exact: true }).click();
    await expect(detail.getByText('Link copied', { exact: true })).toBeVisible();
    expect(await copied(page)).toBe(new URL(`/resources?resource=${encodeURIComponent(providerUri)}`, page.url()).href);
    await expect(detail.getByRole('link', { name: 'Open page to print' })).toHaveCount(0);
});

test('a listing that is gone says so', async ({ page }) => {
    await page.route('**/api/**', route => route.fulfill({ status: 404, json: { error: { code: 'NOT_FOUND', message: 'This resource is unavailable.' } } }));
    await page.goto('/places/food-2');
    await expect(page.getByRole('alert')).toContainText('This listing is not available.');
});
