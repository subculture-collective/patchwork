import { readFileSync } from 'node:fs';
import { createServer, type IncomingMessage } from 'node:http';
import type { Pool } from 'pg';
import sharp from 'sharp';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { AttachmentService } from '../attachment-service.js';
import type { PrivateObjectStore } from '../private-object-store.js';
import { createAttachmentHandler } from './attachment-handler.js';
import { authenticateRequest } from './authenticated-request.js';

// The private file responses the Android app decodes, through the real handler
// and service over SQL and object store doubles.
const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    '../../../../packages/mobile-contracts/fixtures/' + name + '.json', import.meta.url,
), 'utf8'));
const listed = fixture('attachment-list');
const authorized = fixture('attachment-authorized');
const uploaded = fixture('attachment-uploaded');
const opened = fixture('attachment-access');
const deleted = fixture('attachment-deleted');
const refusals = fixture('attachment-refusals');
type Wire = typeof uploaded.attachment;

const actor = 'did:plc:alice';
const row = (wire: Wire, change: Record<string, unknown> = {}) => ({
    attachment_id: wire.id,
    owner_did: actor,
    purpose: wire.purpose,
    subject_ref: wire.subjectRef,
    filename: wire.filename,
    object_key: 'private/original/fictional',
    derivative_object_key: wire.status === 'clean' ? 'private/clean/fictional' : null,
    declared_mime: wire.declaredMime,
    detected_mime: wire.detectedMime,
    byte_size: String(wire.byteSize),
    status: wire.status,
    upload_token_hash: null as string | null,
    upload_expires_at: new Date(wire.uploadExpiresAt),
    scan_attempt_count: 0,
    retention_expires_at: new Date(wire.retentionExpiresAt),
    created_at: new Date(wire.createdAt),
    updated_at: new Date(wire.updatedAt),
    ...change,
});
let stored: ReturnType<typeof row> | undefined;
let inserted: unknown[] | undefined;
let quota = '0';
let postIsOpen = true;

const query = vi.fn(async (sql: string, params: unknown[] = []) => {
    const rows = (found: unknown[]) => ({ rows: found, rowCount: found.length });
    if (sql.includes('COUNT(*)')) return rows([{ count: quota, bytes: '0' }]);
    if (sql.includes('FROM request_workflows')) return rows(postIsOpen ? [{}] : []);
    if (sql.includes('INSERT INTO private_attachments')) {
        inserted = params;
        stored = row(authorized.attachment, {
            attachment_id: params[0], filename: params[4], declared_mime: params[6], byte_size: String(params[7]),
            upload_token_hash: params[8], upload_expires_at: params[9], retention_expires_at: params[10],
            created_at: params[11], updated_at: params[11],
        });
        return rows([stored]);
    }
    if (sql.includes("status = 'uploaded'")) {
        stored = { ...stored!, status: 'uploaded', detected_mime: params[1] as string, upload_token_hash: null };
        return rows([stored]);
    }
    if (sql.includes('DELETE FROM private_attachments')) { stored = undefined; return rows([]); }
    if (sql.includes('WHERE owner_did = $1')) return rows(listed.attachments.map((wire: Wire) => row(wire)));
    if (sql.includes('WHERE attachment_id = $1') && sql.includes('SELECT *')) {
        return rows(stored?.attachment_id === params[0] ? [stored] : []);
    }
    return rows([]);
});
const pool = { query, connect: async () => ({ query, release: () => undefined }) } as unknown as Pool;
const objects = {
    put: vi.fn(async () => undefined),
    get: async () => Buffer.from('fictional clean bytes'),
    delete: async () => undefined,
} as unknown as PrivateObjectStore;

describe('mobile attachment HTTP contracts', () => {
    const server = createServer();
    let origin: string;
    let image: Buffer;
    beforeAll(async () => {
        image = await sharp({ create: { width: 2, height: 2, channels: 3, background: '#45593b' } }).png().toBuffer();
        const service = new AttachmentService(pool, objects, { scan: vi.fn() }, 's'.repeat(32), 'https://patchwork.example/api');
        const handler = createAttachmentHandler({
            service,
            authenticate: (request: IncomingMessage) => authenticateRequest(request, {
                resolveSession: async () => ({ did: actor }),
                resolveRole: async () => 'user',
            }),
        });
        server.on('request', (request, response) => {
            if (!handler(request, response, new URL(request.url ?? '/', origin))) response.writeHead(404).end();
        });
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('No test port');
        origin = 'http://127.0.0.1:' + address.port;
    });
    afterAll(() => new Promise<void>(resolve => server.close(() => resolve())));
    beforeEach(() => {
        stored = undefined;
        inserted = undefined;
        quota = '0';
        postIsOpen = true;
    });

    const send = async (method: string, path: string, body?: RequestInit['body'], headers: Record<string, string> = {}) => {
        const response = await fetch(origin + path, {
            method, headers: { authorization: 'Bearer member', 'content-type': 'application/json', ...headers }, body,
        });
        return { status: response.status, body: await response.json() as any };
    };
    const authorize = (change: Record<string, unknown> = {}) => send('POST', '/attachments/uploads', JSON.stringify({
        filename: authorized.attachment.filename, declaredMime: 'image/png', byteSize: image.length,
        purpose: 'aid-post', subjectRef: authorized.attachment.subjectRef, ...change,
    }));
    const put = (id: string, token: string, bytes: Buffer = image) => send('PUT', `/attachments/uploads/${id}`,
        new Uint8Array(bytes), { 'content-type': 'image/png', 'x-patchwork-upload-token': token });
    const refused = (name: string) => ({
        status: refusals[name].status,
        body: { error: expect.objectContaining({ code: refusals[name].code }) },
    });
    /** The same fields with the same kinds of values; ids, sizes and times differ on every run. */
    const shape = (value: unknown): unknown => value !== null && typeof value === 'object' && !Array.isArray(value) ?
        Object.fromEntries(Object.entries(value).sort(([a], [b]) => a.localeCompare(b)).map(([key, item]) => [key, shape(item)]))
    :   typeof value;

    it('lists the member’s own files in every state the table allows', async () => {
        expect(await send('GET', '/attachments')).toEqual({ status: 200, body: listed });
        const migration = readFileSync(new URL('../db/migrations/0019_private_attachment_pipeline.sql', import.meta.url), 'utf8');
        const allowed = [.../status IN \(([^)]*)\)/.exec(migration)![1]!.matchAll(/'([^']+)'/g)].map(match => match[1]);
        // The list leaves out what is being deleted.
        expect(new Set(listed.attachments.map((wire: Wire) => wire.status)))
            .toEqual(new Set(allowed.filter(status => status !== 'deleted' && status !== 'deletion-pending')));
    });

    it('takes one upload per authorization, and says so when it is repeated', async () => {
        const first = await authorize();
        expect(first.status).toBe(201);
        expect(shape(first.body)).toEqual(shape(authorized));
        const { attachment, upload } = first.body;
        expect(attachment).toMatchObject({ status: 'authorized', subjectRef: authorized.attachment.subjectRef });

        const sent = await put(attachment.id, upload.token);
        expect(sent.status).toBe(200);
        expect(shape(sent.body)).toEqual(shape(uploaded));
        expect(sent.body.attachment.status).toBe('uploaded');
        expect(await put(attachment.id, upload.token)).toEqual(refused('expired'));
        expect(objects.put).toHaveBeenCalledTimes(1);
    });

    it('does not repeat an authorization, so the app must not count on a key', async () => {
        const first = await authorize();
        expect((await authorize()).body.attachment.id).not.toBe(first.body.attachment.id);
    });

    it('refuses a full account, a closed post and a file that is not what was announced', async () => {
        quota = '25';
        expect(await authorize()).toEqual(refused('quota'));
        quota = '0';
        postIsOpen = false;
        expect(await authorize()).toEqual(refused('postClosed'));
        postIsOpen = true;
        expect(await authorize({ declaredMime: 'image/heic' })).toEqual(refused('invalid'));
        expect(inserted).toBeUndefined();
        const { attachment, upload } = (await authorize()).body;
        expect(await put(attachment.id, upload.token, Buffer.alloc(image.length, 'x'))).toEqual(refused('content'));
        expect(await put(attachment.id, upload.token, Buffer.alloc(10 * 1024 * 1024 + 1))).toEqual(refused('size'));
    });

    it('gives access to a clean file only, through an address with a signature', async () => {
        stored = row(opened.attachment);
        const access = await send('POST', '/attachments/access', JSON.stringify({ attachmentId: opened.attachment.id }));
        expect(access.status).toBe(200);
        expect(access.body.attachment).toEqual(opened.attachment);
        const path = (address: string) => new URL(address).pathname;
        expect(path(access.body.access.url)).toBe(path(opened.access.url));
        expect([...new URL(access.body.access.url).searchParams.keys()])
            .toEqual([...new URL(opened.access.url).searchParams.keys()]);

        const content = await fetch(origin + path(access.body.access.url).replace('/api', '') + new URL(access.body.access.url).search,
            { headers: { authorization: 'Bearer member' } });
        expect(content.status).toBe(200);
        expect(await content.text()).toBe('fictional clean bytes');
        expect(content.headers.get('cache-control')).toBe('private, no-store');

        const old = new URL(opened.access.url);
        expect(await send('GET', old.pathname.replace('/api', '') + old.search)).toEqual(refused('accessExpired'));
        stored = row({ ...opened.attachment, status: 'quarantined' });
        expect(await send('POST', '/attachments/access', JSON.stringify({ attachmentId: opened.attachment.id })))
            .toEqual(refused('notClean'));
    });

    it('deletes once, for the owner only', async () => {
        stored = row({ ...opened.attachment, id: deleted.attachmentId }, { owner_did: 'did:plc:bob' });
        expect(await send('DELETE', `/attachments/${deleted.attachmentId}`)).toEqual(refused('notTheOwner'));
        stored = row({ ...opened.attachment, id: deleted.attachmentId });
        expect(await send('DELETE', `/attachments/${deleted.attachmentId}`)).toEqual({ status: 202, body: deleted });
        expect(await send('DELETE', `/attachments/${deleted.attachmentId}`)).toEqual(refused('gone'));
    });
});
