import type { IncomingMessage, ServerResponse } from 'node:http';
import type { Pool } from 'pg';
import { placePath, placeResourceUri, type ApiQueryDirectoryResponse } from '@patchwork/shared';
import type { ApiRouteResult } from '../query-service.js';
import { unmarked } from '../moderation-marks.js';

/**
 * HTML for /places/<id>, so that search engines and link previews can read one listing.
 * nginx in the web image asks for it and inserts the app's own <head> at the include below;
 * the app then replaces the plain content.
 */
const shellHead = '<!--# include virtual="/shell/head.html" -->';

/**
 * Listings offered to search engines: the Chicago area only for now, and never a shelter, a
 * library branch, a place its source no longer confirms, or one a moderator removed from lists. Vivery's terms restrict copying, so
 * its listings are left out too. Every listing still has a page to share and print.
 */
const searchable = `FROM public_resource_listings l
    JOIN indexer_directory_resource_projections p ON p.uri = l.resource_uri AND p.record_origin = 'sourced-public'
    WHERE l.listed AND NOT l.is_shelter AND l.address_doubt IS NULL AND p.category NOT IN ('shelter', 'library')
        AND COALESCE(l.source_snapshot->>'sourceId', '') NOT LIKE 'vivery-%'
        AND p.latitude BETWEEN 41.52 AND 42.24 AND p.longitude BETWEEN -88.11 AND -87.15
        AND ${unmarked('l.resource_uri')}`;

const categoryLabels: Record<string, string> = {
    'food-bank': 'Food bank', clinic: 'Clinic', shelter: 'Shelter', 'legal-aid': 'Legal aid', library: 'Library', hotline: 'Hotline',
};

const escape = (value: string) => value.replace(/[&<>"']/g, character =>
    ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[character]!);
const shorten = (value: string, length: number) => value.length <= length ? value : `${value.slice(0, length - 1).replace(/\s+\S*$/, '')}…`;
const webUrl = (value: unknown) => {
    try { const url = new URL(String(value)); return ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password ? url.href : undefined; } catch { return undefined; }
};

type Place = ApiQueryDirectoryResponse['results'][number] & {
    exactPublicAddress?: { streetAddress: string };
    publicListing?: { sourceName: string; sourceUrl: string; sourceRetrievedAt: string };
};

export const renderPlacePage = (place: Place, origin: string, inSearch: boolean): string => {
    const area = place.serviceArea ?? '';
    const address = place.exactPublicAddress?.streetAddress;
    const category = categoryLabels[place.category] ?? 'Community resource';
    const checked = place.publicListing?.sourceRetrievedAt.slice(0, 10);
    const website = webUrl(place.contact.url);
    const phone = place.contact.phone;
    const url = origin + placePath(place.uri)!;
    const title = `${place.name}${area ? `, ${area}` : ''} | Patchwork`;
    const description = shorten([`${category}${address ? ` at ${address}` : area ? ` in ${area}` : ''}.`, place.openHours, place.eligibilityNotes].filter(Boolean).join(' '), 200);
    const data = {
        '@context': 'https://schema.org', '@type': 'Place', name: place.name, url,
        ...(address ? { address } : {}), ...(phone ? { telephone: phone } : {}),
    };
    const meta = (key: 'name' | 'property', name: string, content: string) => `<meta ${key}="${name}" content="${escape(content)}">`;
    const paragraph = (value: string | undefined) => value ? `<p>${escape(value)}</p>` : '';
    return `${shellHead}<title>${escape(title)}</title>${meta('name', 'description', description)}<link rel="canonical" href="${escape(url)}">`
        + (inSearch ? '' : meta('name', 'robots', 'noindex'))
        + meta('property', 'og:type', 'website') + meta('property', 'og:title', title) + meta('property', 'og:description', description)
        + meta('property', 'og:url', url) + meta('name', 'twitter:title', title) + meta('name', 'twitter:description', description)
        + `<script type="application/ld+json">${JSON.stringify(data).replaceAll('<', '\\u003c')}</script></head><body><div id="root"><main>`
        + `<h1>${escape(place.name)}</h1>${place.moderationVisibility ? '<p>A moderator removed this listing from public lists.</p>' : ''}<p>${escape(category)}</p>${paragraph(address ?? area)}${paragraph(phone)}`
        + (website ? `<p><a href="${escape(website)}" rel="noopener noreferrer">${escape(website)}</a></p>` : '')
        + paragraph(place.openHours) + paragraph(place.eligibilityNotes)
        + (checked ? paragraph(`Source: ${place.publicListing!.sourceName}, checked ${checked}. Confirm details with the provider before you go.`) : '')
        + '</main></div></body></html>';
};

const notFoundPage = `${shellHead}<title>Page not found | Patchwork</title><meta name="robots" content="noindex"></head>`
    + '<body><div id="root"><main><h1>Page not found</h1><p>This listing is not available.</p></main></div></body></html>';

export const createPlacePageHandler = (dependencies: {
    pool: Pick<Pool, 'query'>;
    queryResource(params: URLSearchParams): Promise<ApiRouteResult>;
    publicOrigin: string;
}) => (request: IncomingMessage, response: ServerResponse, requestUrl: URL): boolean => {
    if (request.method !== 'GET' || !['/pages/place', '/pages/sitemap-places'].includes(requestUrl.pathname)) return false;
    const send = (status: number, type: string, body: string) => {
        response.writeHead(status, { 'content-type': `${type}; charset=utf-8`, 'cache-control': 'no-cache' });
        response.end(body);
    };
    void (async () => {
        if (requestUrl.pathname === '/pages/sitemap-places') {
            const { rows } = await dependencies.pool.query<{ uri: string; checked: string }>(
                `SELECT l.resource_uri AS uri, to_char(l.source_retrieved_at AT TIME ZONE 'UTC', 'YYYY-MM-DD') AS checked ${searchable} ORDER BY l.resource_uri LIMIT 50000`);
            send(200, 'application/xml', '<?xml version="1.0" encoding="UTF-8"?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">'
                + rows.flatMap(row => { const path = placePath(row.uri); return path ? [`<url><loc>${dependencies.publicOrigin}${path}</loc><lastmod>${row.checked}</lastmod></url>`] : []; }).join('') + '</urlset>');
            return;
        }
        const uri = placeResourceUri(`/places/${requestUrl.searchParams.get('id') ?? ''}`);
        const result = uri ? await dependencies.queryResource(new URLSearchParams({ uri })) : undefined;
        if (!uri || result?.statusCode !== 200) { send(result && result.statusCode >= 500 ? 503 : 404, 'text/html', notFoundPage); return; }
        const inSearch = await dependencies.pool.query(`SELECT 1 ${searchable} AND l.resource_uri = $1`, [uri]);
        send(200, 'text/html', renderPlacePage((result.body as ApiQueryDirectoryResponse).results[0] as Place, dependencies.publicOrigin, inSearch.rows.length > 0));
    })().catch((error: unknown) => {
        console.error(JSON.stringify({ level: 'error', event: 'place_page_failed', error: error instanceof Error ? error.message : 'Unknown error' }));
        // nginx answers a 503 with the app itself, which loads the listing from the API.
        send(503, 'text/html', notFoundPage);
    });
    return true;
};
