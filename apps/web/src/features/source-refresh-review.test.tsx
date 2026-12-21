// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, expect, it, vi } from 'vitest';
import { ServiceEvidence } from './source-refresh-review';

vi.mock('../i18n', () => ({ useLocale: () => ({ t: (key: string) => key }) }));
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
    const options = (article: Element) => [...article.querySelectorAll('option')].map(option => option.value);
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
