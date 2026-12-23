import { createServer, type Server } from 'node:http';
import type { AddressInfo } from 'node:net';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { AccountPrivacyService } from './account-privacy-service.js';
import { createProviderLinkHandler } from './http/provider-link-handler.js';
import { PublicHttpError } from './http/error-response.js';
import { ProviderLinkService } from './provider-link-service.js';
import { PostgresProjectionQueryService } from './query-service.js';
import { ResourceCorrectionService } from './resource-correction-service.js';

const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL });
const service = new ProviderLinkService(pool);
const corrections = new ResourceCorrectionService(pool);
const uri = 'at://did:plc:provider-link-fixture/app.patchwork.directory.resource/pantry';
const reviewer = 'did:plc:provider-link-reviewer';
const linkInput = { resourceUri: uri, recipient: 'office@example.org', recipientUrl: 'https://example.org/contact' };
const newToken = async () => (await service.create(reviewer, linkInput)).token;
const published = async () => (await new PostgresProjectionQueryService(pool).queryResource(new URLSearchParams({ uri }))).body as unknown as {
    results: { openHours: string; updatedAt: string; contact: unknown; publicListing: { providerConfirmedAt?: string } }[];
};
const confirmedAt = async () => (await published()).results[0]!.publicListing.providerConfirmedAt;
/** The answer as the page sends it: what it showed, and the fields as the provider left them. */
const answer = async (token: string, changes: Record<string, string> = {}, note?: string) => {
    const { details: seen } = await service.open({ token });
    return { token, seen, ...(note ? { note } : {}), details: {
        name: seen.name ?? '', openHours: seen.openHours ?? '', eligibilityNotes: seen.eligibilityNotes ?? '', url: seen.url ?? '', phone: seen.phone ?? '', ...changes } };
};
const review = async () => (await corrections.list(reviewer, true, 1)).items.find(item => item.resource_uri === uri);

describe('provider confirmation links', () => {
    beforeAll(async () => {
        await pool.query(`INSERT INTO public_resource_listings(resource_uri,source_name,source_url,source_retrieved_at,source_snapshot,source_expires_at,street_address,postal_code,latitude,longitude,public_access)
            VALUES($1,'Fixture','https://example.org',NOW(),'{}',NOW()+INTERVAL '30 days','1 Test Street','60608',41.85,-87.67,'Public') ON CONFLICT DO NOTHING`, [uri]);
        await pool.query("INSERT INTO platform_roles(did,role,updated_by,updated_at) VALUES($1,'moderator',$1,NOW()) ON CONFLICT(did) DO UPDATE SET role='moderator'", [reviewer]);
    });
    beforeEach(async () => {
        await pool.query('DELETE FROM resource_corrections WHERE resource_uri=$1', [uri]);
        await pool.query('DELETE FROM resource_provider_links WHERE resource_uri=$1', [uri]);
        await pool.query("UPDATE public_resource_listings SET listed=TRUE,provider_confirmed_at=NULL,provider_confirmed_details=NULL,street_address='1 Test Street' WHERE resource_uri=$1", [uri]);
        await pool.query('DELETE FROM indexer_directory_resource_projections WHERE uri=$1', [uri]);
        await pool.query(`INSERT INTO indexer_directory_resource_projections(uri,collection,author_did_hash,name,service_area,category,verification_status,contact,searchable_text,open_hours,operational_status,record_created_at,record_updated_at,source_cursor,source_event_id,record_origin)
            VALUES($1,'app.patchwork.directory.resource',repeat('b',64),'Test pantry','Chicago','food-bank','unverified','{"url":"https://example.org","phone":"312-555-0100"}','test pantry','Contact the provider for hours.','unknown',NOW(),NOW(),1,'provider-link-fixture','sourced-public')`, [uri]);
    });
    afterAll(async () => {
        await pool.query('DELETE FROM resource_corrections WHERE resource_uri=$1', [uri]);
        await pool.query('DELETE FROM indexer_directory_resource_projections WHERE uri=$1', [uri]);
        await pool.query('DELETE FROM public_resource_listings WHERE resource_uri=$1', [uri]);
        await pool.end();
    });

    it('lets only a reviewer make a link, and stores no usable copy of it', async () => {
        await expect(service.create('did:plc:ordinary', linkInput)).rejects.toMatchObject({ code: 'REVIEWER_REQUIRED' });
        await expect(service.list('did:plc:ordinary', uri)).rejects.toMatchObject({ code: 'REVIEWER_REQUIRED' });
        const link = await service.create(reviewer, linkInput);
        const stored = await pool.query('SELECT k.*,a.details FROM resource_provider_links k JOIN public_resource_audit_events a USING(resource_uri) WHERE resource_uri=$1', [uri]);
        expect(JSON.stringify([stored.rows, await service.list(reviewer, uri)])).not.toContain(link.token);
        expect((await service.list(reviewer, uri)).links).toMatchObject([{ id: link.id, recipient: 'office@example.org', status: 'waiting' }]);
        expect(await service.open({ token: link.token })).toEqual({ resourceUri: uri, confirmedAt: null, correction: null, details: {
            name: 'Test pantry', openHours: 'Contact the provider for hours.', eligibilityNotes: null, url: 'https://example.org', phone: '312-555-0100', streetAddress: '1 Test Street' } });
    });

    it('dates an unchanged listing as confirmed until any part of it changes', async () => {
        const token = await newToken();
        expect(await confirmedAt()).toBeUndefined();
        expect(await service.answer(await answer(token))).toEqual({ result: 'confirmed' });
        expect(await confirmedAt()).toEqual(expect.any(String));
        expect(await review()).toBeUndefined();
        expect((await service.list(reviewer, uri)).links[0]).toMatchObject({ status: 'confirmed' });
        await pool.query("UPDATE public_resource_listings SET street_address='2 Test Street' WHERE resource_uri=$1", [uri]);
        expect(await confirmedAt()).toBeUndefined();
        await pool.query("UPDATE public_resource_listings SET street_address='1 Test Street' WHERE resource_uri=$1", [uri]);
        await pool.query("UPDATE indexer_directory_resource_projections SET open_hours='Mondays' WHERE uri=$1", [uri]);
        expect(await confirmedAt()).toBeUndefined();
    });

    it('sends changes to a reviewer, and confirms the listing once exactly those are applied', async () => {
        const token = await newToken();
        const submission = await answer(token, { openHours: 'Tuesdays 9 am to noon', phone: '' });
        expect(await service.answer(submission)).toEqual({ result: 'sent' });
        // A lost response is retried with the same answer.
        expect(await service.answer(submission)).toEqual({ result: 'sent' });
        await expect(service.answer({ ...submission, note: 'We also moved.' })).rejects.toMatchObject({ code: 'ALREADY_ANSWERED' });
        expect((await published()).results[0]).toMatchObject({ openHours: 'Contact the provider for hours.' });
        const item = (await review())!;
        const patch = { openHours: 'Tuesdays 9 am to noon', contact: { url: 'https://example.org' } };
        expect(item).toMatchObject({ explanation: '', provider_answer: { patch }, provider_link: { recipient: 'office@example.org', recipientUrl: 'https://example.org/contact' } });
        expect((await service.open({ token })).correction).toMatchObject({ status: 'pending' });
        await corrections.decide(reviewer, { id: item.id, revision: 1, action: 'applied', response: 'Thank you, updated.', patch, expectedUpdatedAt: (await published()).results[0]!.updatedAt });
        expect((await published()).results[0]).toMatchObject({ openHours: 'Tuesdays 9 am to noon', contact: { url: 'https://example.org' } });
        expect(await confirmedAt()).toBe(item.submitted_at.toISOString());
        expect((await service.open({ token })).correction).toMatchObject({ status: 'applied', response: 'Thank you, updated.' });
        expect((await service.list(reviewer, uri)).links[0]).toMatchObject({ status: 'corrected' });
    });

    it('does not confirm a listing when a reviewer edits the answer or the provider adds a note', async () => {
        for (const [note, openHours] of [[undefined, 'Tuesdays, 9 to 12'], ['We moved to 5 Other Street.', 'Tuesdays']] as const) {
            const token = await newToken();
            await service.answer(await answer(token, { openHours: 'Tuesdays' }, note));
            const item = (await review())!;
            await corrections.decide(reviewer, { id: item.id, revision: 1, action: 'applied', response: 'Thank you, updated.', patch: { openHours }, expectedUpdatedAt: (await published()).results[0]!.updatedAt });
            expect((await published()).results[0]).toMatchObject({ openHours });
            expect(await confirmedAt()).toBeUndefined();
        }
    });

    it('asks again when the listing changed while the page was open, and refuses unusable details', async () => {
        const token = await newToken();
        const stale = await answer(token);
        await pool.query("UPDATE indexer_directory_resource_projections SET open_hours='Mondays' WHERE uri=$1", [uri]);
        await expect(service.answer(stale)).rejects.toMatchObject({ code: 'LISTING_CHANGED' });
        await expect(service.answer(await answer(token, { openHours: '' }))).rejects.toMatchObject({ name: 'ZodError' });
        await expect(service.answer(await answer(token, { url: 'javascript:alert(1)' }))).rejects.toMatchObject({ name: 'ZodError' });
        expect(await review()).toBeUndefined();
    });

    it('closes a withdrawn, expired or unlisted link, but still shows the decision after expiry', async () => {
        const withdrawn = await service.create(reviewer, linkInput);
        const closed = { code: 'LINK_UNAVAILABLE' };
        const saved = await answer(withdrawn.token);
        await service.revoke(reviewer, { id: withdrawn.id });
        await expect(service.open({ token: withdrawn.token })).rejects.toMatchObject(closed);
        await expect(service.answer(saved)).rejects.toMatchObject(closed);
        await expect(service.open({ token: 'f'.repeat(64) })).rejects.toMatchObject(closed);
        const [answered, unanswered] = [await newToken(), await newToken()];
        await service.answer(await answer(answered, { openHours: 'Tuesdays' }));
        const late = await answer(unanswered);
        await pool.query("UPDATE resource_provider_links SET expires_at=NOW()-INTERVAL '1 day' WHERE resource_uri=$1", [uri]);
        expect((await service.open({ token: answered })).correction).toMatchObject({ status: 'pending' });
        await expect(service.open({ token: unanswered })).rejects.toMatchObject(closed);
        await expect(service.answer(late)).rejects.toMatchObject(closed);
        await pool.query('UPDATE public_resource_listings SET listed=FALSE WHERE resource_uri=$1', [uri]);
        await expect(service.open({ token: answered })).rejects.toMatchObject(closed);
        await expect(service.create(reviewer, linkInput)).rejects.toMatchObject({ code: 'RESOURCE_NOT_FOUND' });
    });

    it('forgets old links and a deactivated reviewer', async () => {
        await newToken();
        await pool.query("UPDATE resource_provider_links SET created_by='did:plc:provider-link-leaver' WHERE resource_uri=$1", [uri]);
        await new AccountPrivacyService(pool).deactivate('did:plc:provider-link-leaver', 'provider-link-test');
        expect((await pool.query('SELECT created_by FROM resource_provider_links WHERE resource_uri=$1', [uri])).rows).toEqual([{ created_by: null }]);
        await service.retain(new Date(Date.now() + 390 * 86_400_000));
        expect((await service.list(reviewer, uri)).links).toHaveLength(1);
        await service.retain(new Date(Date.now() + 396 * 86_400_000));
        expect((await service.list(reviewer, uri)).links).toHaveLength(0);
    });

    it('needs an account to make links but not to open or answer one', async () => {
        const handler = createProviderLinkHandler(service, async () => { throw new PublicHttpError(401, 'AUTHENTICATION_REQUIRED', 'Sign in.'); });
        const server: Server = createServer((request, response) => { if (!handler(request, response, new URL(request.url!, 'http://localhost'))) { response.statusCode = 404; response.end(); } });
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const call = (path: string, body?: unknown) => fetch(`http://127.0.0.1:${(server.address() as AddressInfo).port}/resource-corrections/links${path}`,
            body ? { method: 'POST', body: JSON.stringify(body), headers: { 'content-type': 'application/json' } } : {});
        try {
            expect((await call(`?resourceUri=${encodeURIComponent(uri)}`)).status).toBe(401);
            expect((await call('', linkInput)).status).toBe(401);
            expect((await call('/open')).status).toBe(405);
            const token = await newToken();
            const opened = await call('/open', { token });
            expect([opened.status, opened.headers.get('cache-control')]).toEqual([200, 'no-store']);
            expect((await call('/answer', { token, details: {} })).status).toBe(400);
            expect(await (await call('/answer', await answer(token))).json()).toEqual({ result: 'confirmed' });
            expect((await call('/open', { token: 'nope' })).status).toBe(400);
        } finally { server.close(); }
    });
});
