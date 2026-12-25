// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, expect, it, vi } from 'vitest';
import { ServiceReview } from './service-review';
import { ServiceEvidence } from './source-refresh-review';

vi.mock('../i18n', () => ({ useLocale: () => ({
    t: (key: string, values?: Record<string, unknown>) => values ? `${key} ${Object.values(values).join(' ')}` : key,
    fmt: { longDate: (value: string) => value },
}) }));
afterEach(() => vi.unstubAllGlobals());

const service = { id: 'legacy:site:service:phone', name: 'Phone support' };
const loadButton = (host: HTMLElement) => [...host.querySelectorAll('button')]
    .find(button => /sourceRefresh\.ev(Inspect|More|Loading)$/.test(button.textContent ?? '')) ?? null;
const date = '2026-12-01T00:00:00Z';
const page = (id: string, subjectId = service.id) => Response.json({
    evaluatedAt: date, nextCursor: id === 'first' ? id : null,
    items: [{ current: id === 'first', assertion: {
        id, subjectType: 'service', subjectId, field: 'cost', value: id === 'first' ? 'Free' : '$5',
        evidence: { sourceId: id, sourceName: 'Publisher', sourceUrl: 'https://example.org',
            observedAt: date, confirmedAt: date, expiresAt: '2027-01-01T00:00:00Z',
            reviewState: 'reviewed', conflictState: id === 'first' ? 'none' : 'open', rawSha256: null },
    } }],
});

const options = (article: Element) => [...article.querySelectorAll('option')].map(option => option.value);

it('loads only on demand, rejects unrelated evidence and retains alternatives across retries', async () => {
    const send = vi.fn().mockResolvedValueOnce(page('first'))
        .mockResolvedValueOnce(page('wrong', 'other')).mockResolvedValueOnce(page('last'));
    vi.stubGlobal('fetch', send);
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    const host = document.createElement('div');
    const root = createRoot(host);
    const load = () => act(async () => { loadButton(host)!.click(); });
    await act(async () => root.render(<ServiceEvidence service={service} />));
    expect(send).not.toHaveBeenCalled();
    await load();
    expect(host.textContent).toContain('Free');
    await load();
    expect(host.querySelector('[role=alert]')).toBeTruthy();
    expect(host.textContent).not.toContain('$5');
    await load();
    expect(JSON.parse(send.mock.calls[2]![1].body)).toEqual({
        subjectType: 'service', subjectId: service.id, after: 'first',
    });
    expect(host.textContent).toContain('Free');
    expect(host.textContent).toContain('$5');
    expect(host.textContent).toContain('sourceRefresh.evOpen');
    expect(loadButton(host)).toBeNull();
    await act(async () => root.unmount());
});

it('distinguishes an empty evidence page from a failed request', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({
        evaluatedAt: date, items: [], nextCursor: null,
    })));
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    const host = document.createElement('div');
    const root = createRoot(host);
    await act(async () => root.render(<ServiceEvidence service={service} />));
    await act(async () => { loadButton(host)!.click(); });
    expect(host.querySelector('[role=status]')?.textContent).toContain('sourceRefresh.evEmpty');
    expect(host.querySelector('[role=alert]')).toBeNull();
    await act(async () => root.unmount());
});

const evidence = (patch: Record<string, unknown> = {}) => ({ sourceId: 'publisher', sourceName: 'Publisher',
    sourceUrl: 'https://example.org', observedAt: date, confirmedAt: date, expiresAt: '2099-01-01T00:00:00Z',
    reviewState: 'pending', conflictState: 'none', rawSha256: null, ...patch });
const pending = { id: 'cost-a', subjectType: 'service', subjectId: service.id, field: 'cost', value: 'Free', evidence: evidence() };
const undated = { ...pending, id: 'cost-b', value: '$5', evidence: evidence({ confirmedAt: null, expiresAt: null }) };
const decided = (revision: number, decision: string, reviewState: string) => ({ revision, decision, reviewState,
    conflictState: 'none', reviewerDid: 'did:example:reviewer', reason: 'Matches the publisher page.', decidedAt: date });

it('offers only allowed decisions, sends the revision it saw and shows the recorded result', async () => {
    const send = vi.fn()
        .mockResolvedValueOnce(Response.json({ evaluatedAt: date, nextCursor: null, items: [
            { assertion: pending, review: null, current: false }, { assertion: undated, review: null, current: false }] }))
        .mockResolvedValueOnce(Response.json({ assertion: pending, review: decided(1, 'accept', 'reviewed'), current: true }))
        .mockResolvedValueOnce(Response.json({ error: { code: 'DIRECTORY_ASSERTION_CHANGED', message: 'Changed.' } }, { status: 409 }));
    vi.stubGlobal('fetch', send);
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    const host = document.createElement('div');
    const root = createRoot(host);
    await act(async () => root.render(<ServiceEvidence service={service} />));
    await act(async () => { loadButton(host)!.click(); });
    const [first, second] = [...host.querySelectorAll('article')];
    expect(options(first!)).toEqual(['accept', 'reject', 'flag-conflict']);
    expect(options(second!)).toEqual(['reject', 'flag-conflict']);
    expect(second!.textContent).toContain('sourceRefresh.evAcceptBlocked');
    const decide = async (article: Element, decision: string) => {
        article.querySelector('select')!.value = decision;
        article.querySelector('textarea')!.value = 'Matches the publisher page.';
        await act(async () => { article.querySelector('form')!.requestSubmit(); });
    };
    await decide(first!, 'accept');
    expect(JSON.parse(send.mock.calls[1]![1].body)).toEqual({
        assertionId: 'cost-a', decision: 'accept', expectedRevision: 0, reason: 'Matches the publisher page.' });
    const updated = host.querySelectorAll('article')[0]!;
    expect(updated.textContent).toContain('sourceRefresh.evCurrent');
    expect(updated.textContent).toContain('sourceRefresh.ev_reviewed');
    expect(updated.textContent).toContain('sourceRefresh.evLastDecision');
    expect(options(updated)).toEqual(['reject', 'flag-conflict']);
    await decide(updated, 'reject');
    expect(JSON.parse(send.mock.calls[2]![1].body)).toMatchObject({ decision: 'reject', expectedRevision: 1 });
    expect(updated.querySelector('[role=alert]')?.textContent).toBe('sourceRefresh.evChanged');
    expect(updated.textContent).toContain('sourceRefresh.ev_reviewed');
    await act(async () => root.unmount());
});

it('shows readable facts with their wording and accepts them together, except competing values', async () => {
    const fact = (id: string, field: string, value: unknown, patch = {}) =>
        ({ assertion: { ...pending, id, field, value, evidence: evidence(patch) }, review: null, current: false });
    const items = [
        fact('hours', 'hours', { timezone: 'America/Chicago', weekly: [{ day: 3, start: 540, end: 720 }],
            exceptions: [{ date: '2026-12-25', intervals: [] }] }, { excerpt: 'Wednesdays 9:00am - 12:00pm' }),
        fact('delivery', 'delivery', 'in-person'),
        fact('cost-a', 'cost', 'Free'), fact('cost-b', 'cost', '$5'),
        fact('old', 'documents', ['Photo ID'], { expiresAt: '2026-12-02T00:00:00Z' }),
    ];
    const send = vi.fn()
        .mockResolvedValueOnce(Response.json({ evaluatedAt: date, nextCursor: null, items }))
        .mockResolvedValueOnce(Response.json({ assertion: items[0]!.assertion, review: decided(1, 'accept', 'reviewed'), current: true }))
        .mockResolvedValueOnce(Response.json({ error: { code: 'INDEPENDENT_REVIEW_REQUIRED', message: 'No.' } }, { status: 403 }));
    vi.stubGlobal('fetch', send);
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    const host = document.createElement('div');
    const root = createRoot(host);
    await act(async () => root.render(<ServiceEvidence service={service} />));
    await act(async () => { loadButton(host)!.click(); });
    expect(host.textContent).toContain('profileEditor.days.3: 09:00–12:00');
    expect(host.textContent).toContain('2026-12-25: serviceDetails.closed');
    expect(host.querySelector('h4')?.textContent).toBe('sourceRefresh.ev_hours · sourceRefresh.evUndecided');
    expect(host.querySelector('blockquote')?.textContent).toBe('“Wednesdays 9:00am - 12:00pm”');
    expect(host.textContent).toContain('sourceRefresh.evMissing sourceRefresh.ev_serviceArea');
    const form = [...host.querySelectorAll('form')].find(entry => entry.textContent?.includes('evAcceptAll 2'))!;
    form.querySelector('textarea')!.value = 'Compared with the provider page.';
    await act(async () => { form.requestSubmit(); });
    expect(send.mock.calls.slice(1).map(call => JSON.parse(call[1].body))).toEqual(['hours', 'delivery'].map(assertionId =>
        ({ assertionId, decision: 'accept', expectedRevision: 0, reason: 'Compared with the provider page.' })));
    expect(host.querySelector('[role=alert]')?.textContent).toBe('sourceRefresh.evIndependent');
    expect(host.querySelectorAll('article')[0]!.textContent).toContain('sourceRefresh.ev_reviewed');
    await act(async () => root.unmount());
});

it('says who collected a fact and leaves the reviewer their own facts to somebody else', async () => {
    const fact = (id: string, field: string, value: unknown, collectedBy?: unknown) =>
        ({ assertion: { ...pending, id, field, value, evidence: evidence() }, review: null, current: false, ...(collectedBy ? { collectedBy } : {}) });
    const items = [
        fact('mine', 'delivery', 'in-person', { kind: 'you' }),
        fact('theirs', 'documents', ['Photo ID'], { kind: 'account' }),
        fact('import', 'cost', 'Free', { kind: 'source', name: 'claude-agent' }),
        fact('old', 'languages', ['English']),
    ];
    const send = vi.fn().mockResolvedValueOnce(Response.json({ evaluatedAt: date, nextCursor: null, items }));
    vi.stubGlobal('fetch', send);
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    const host = document.createElement('div');
    const root = createRoot(host);
    await act(async () => root.render(<ServiceEvidence service={service} />));
    await act(async () => { loadButton(host)!.click(); });
    const [mine, ...others] = [...host.querySelectorAll('article')];
    expect(mine!.textContent).toContain('sourceRefresh.evCollected_you');
    expect(options(mine!)).toEqual([]);
    expect(others.map(article => [...article.querySelectorAll('p')].map(line => line.textContent).find(text => text?.startsWith('sourceRefresh.evCollected')))).toEqual(
        ['sourceRefresh.evCollected_account', 'sourceRefresh.evCollected_source claude-agent', 'sourceRefresh.evCollectedUnknown']);
    expect(others.every(article => options(article).includes('accept'))).toBe(true);
    expect(host.textContent).toContain('evAcceptAll 3');
    await act(async () => root.unmount());
});

it('lists services that need a decision and pages through them', async () => {
    const item = (id: string) => ({ id, name: 'Food pantry', organizationName: 'Pantry', expiresAt: '2027-01-21T00:00:00Z',
        listing: { resourceUri: 'at://catalog/' + id, name: 'Pantry site' } });
    const send = vi.fn()
        .mockResolvedValueOnce(Response.json({ items: [item('a')], nextCursor: 'a' }))
        .mockResolvedValueOnce(Response.json({ items: [item('b')], nextCursor: null }))
        .mockResolvedValueOnce(Response.json({ items: [], nextCursor: null }));
    vi.stubGlobal('fetch', send);
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', true);
    const host = document.createElement('div');
    const root = createRoot(host);
    const path = (index: number) => { const url = new URL(String(send.mock.calls[index]![0]), 'http://x'); return url.pathname + url.search; };
    await act(async () => root.render(<ServiceReview />));
    expect(path(0)).toMatch(/\/admin\/source-refresh\/directory-evidence\/services\?status=pending$/);
    expect(host.querySelector('h3')?.textContent).toBe('Pantry · Food pantry');
    expect(host.querySelector('article a')?.getAttribute('href')).toBe('/resources?resource=at%3A%2F%2Fcatalog%2Fa');
    await act(async () => { [...host.querySelectorAll('button')].at(-1)!.click(); });
    expect(path(1)).toContain('status=pending&after=a');
    expect(host.querySelectorAll('h3')).toHaveLength(2);
    const select = host.querySelector('select')!;
    await act(async () => { select.value = 'resolved'; select.dispatchEvent(new Event('change', { bubbles: true })); });
    expect(path(2)).toContain('status=resolved');
    expect(host.querySelector('[role=status]')?.textContent).toBe('serviceReview.empty');
    await act(async () => root.unmount());
});
