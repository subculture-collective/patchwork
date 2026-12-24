import { renderToStaticMarkup } from 'react-dom/server';
import { afterEach, expect, it, vi } from 'vitest';
import { fetchAidPostViaApi, fetchResourceViaApi } from '../features/api-client';
import { ModerationNotice } from './ModerationNotice';

vi.mock('../i18n', () => ({ useLocale: () => ({ t: (key: string) => key }) }));
afterEach(() => vi.unstubAllGlobals());

it('tells the owner and everyone else what the mark does, and says nothing without one', () => {
    expect(renderToStaticMarkup(<ModerationNotice />)).toBe('');
    expect(renderToStaticMarkup(<ModerationNotice mark='delisted' />)).toContain('moderationNotice.delisted<');
    expect(renderToStaticMarkup(<ModerationNotice mark='delisted' owner />)).toContain('moderationNotice.delistedOwner');
    expect(renderToStaticMarkup(<ModerationNotice mark='suspended' owner />)).toContain('moderationNotice.suspendedOwner');
});

it.each([['delisted', 'delisted'], ['suspended', 'suspended'], ['blurred', undefined], [undefined, undefined]])(
    'reads the mark %s of a post and of a resource', async (moderationVisibility, expected) => {
        const uri = 'at://did:example:one/app.patchwork.example/item';
        vi.stubGlobal('fetch', vi.fn(async () => Response.json({ total: 1, results: [{
            uri, authorDid: 'did:example:one', title: 'Fictional request', name: 'Fictional resource', summary: 'Fictional text',
            category: 'food', status: 'open', urgency: 'low', updatedAt: '2026-12-01T00:00:00Z', moderationVisibility,
        }] })));
        for (const read of [fetchAidPostViaApi, fetchResourceViaApi]) {
            const result = await read(uri);
            expect(result.ok && result.data.moderationVisibility).toBe(expected);
        }
    });
