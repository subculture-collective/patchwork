// @vitest-environment jsdom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, expect, it, vi } from 'vitest';
import { ServiceEvidence } from './source-refresh-review';

vi.mock('../i18n', () => ({ useLocale: () => ({ t: (key: string) => key }) }));
afterEach(() => vi.unstubAllGlobals());

const service = { id: 'legacy:site:service:phone', name: 'Phone support' };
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
    const load = () => act(async () => { host.querySelector('button')!.click(); });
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
    expect(host.querySelector('button')).toBeNull();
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
    await act(async () => { host.querySelector('button')!.click(); });
    expect(host.querySelector('[role=status]')?.textContent).toContain('sourceRefresh.evEmpty');
    expect(host.querySelector('[role=alert]')).toBeNull();
    await act(async () => root.unmount());
});
