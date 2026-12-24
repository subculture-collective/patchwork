import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import type { Pool, PoolClient } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { DurableNotificationService, type EmailProvider } from '../durable-notification-service.js';
import type { FcmSender } from '../fcm-sender.js';
import { authenticateRequest } from './authenticated-request.js';
import { createNotificationHandler } from './notification-handler.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    `../../../../packages/mobile-contracts/fixtures/${name}.json`, import.meta.url), 'utf8'));
const list = fixture('notification-list');
const archived = fixture('notification-list-archived');
const changes = fixture('notification-changes');
const channels = fixture('notification-channels');
const email = fixture('notification-email');
const refusals = fixture('notification-refusals');
type Item = Record<string, unknown> & { read: boolean; archived: boolean };
/** The stored row behind a fixture item. */
const row = (item: Item) => ({
    notification_id: item['id'], recipient_did: item['recipientDid'], notification_type: item['type'],
    template_version: item['templateVersion'], title: item['title'], body: item['body'], priority: item['priority'],
    action_url: item['actionUrl'], metadata: item['metadata'], deduplication_key: item['deduplicationKey'],
    occurred_at: item['createdAt'], updated_at: item['updatedAt'], language: 'en',
    read_at: item.read ? item['updatedAt'] : null, archived_at: item.archived ? item['updatedAt'] : null,
});

describe('mobile notification HTTP contracts', () => {
    const owner = 'did:plc:fictional-member';
    let changed = 1;
    let state: 'none' | 'active' = 'none';
    let insertError: unknown;
    // Stands in for PostgreSQL; durable-notification-service.postgres.test.ts runs the real SQL.
    const query = vi.fn(async (sql: string, parameters: unknown[] = []) => {
        if (sql.includes('FROM notification_intents') && sql.includes('LIMIT')) {
            if (sql.includes('archived_at IS NOT NULL')) return { rows: archived.items.map(row) };
            // One more row than the page holds, so that there is a next page.
            return { rows: [...list.items, ...archived.items].slice(0, Number(parameters.at(-1))).map(row) };
        }
        if (sql.includes('AS unread')) return { rows: [{ total: String(list.total), unread: String(list.unread) }] };
        const expected = channels[state];
        if (sql.includes('FROM account_preferences')) return { rows: state === 'none' ? [] : [{ notifications: expected.preferences }] };
        if (sql.includes('FROM notification_email_endpoints')) return { rows: expected.email === null ? [] : [{
            email_address: expected.email.address, verified_at: expected.phones[0].expiresAt, disabled_at: null }] };
        if (sql.includes('FROM notification_push_subscriptions')) return { rows: [{ count: '0' }] };
        if (sql.includes('FROM notification_installations')) return { rows: expected.phones.map((phone: Record<string, unknown>) => ({
            id: phone['id'], platform: phone['platform'], environment: phone['environment'], expires_at: new Date(String(phone['expiresAt'])) })) };
        if (sql.includes('INSERT INTO notification_email_endpoints') && insertError) throw insertError;
        if (sql.includes('FROM patchwork_browser_sessions')) return { rows: [{}], rowCount: 1 };
        return { rows: [], rowCount: changed };
    });
    const send = vi.fn<EmailProvider['send']>();
    const pool = { query } as unknown as Pool;
    const build = (withEmail: boolean) => createNotificationHandler({
        service: new DurableNotificationService(pool,
            { ...(withEmail ? { email: { send } } : {}), phones: { fcm: {} as FcmSender } },
            { publicWebOrigin: 'https://patchwork.example' }),
        executor: { execute: (_command, effect) => effect({ query } as unknown as PoolClient) },
        authenticate: request => authenticateRequest(request, {
            resolveSession: async () => ({ did: owner }), resolveRole: async () => 'user' }),
    });
    const handlers = { on: build(true), off: build(false) };
    let handler = handlers.on;
    const server = createServer((request, response) => {
        if (!handler(request, response, new URL(request.url ?? '/', 'http://localhost'))) response.writeHead(404).end();
    });
    let origin: string;
    const call = async (method: string, path: string, body?: unknown) => {
        const response = await fetch(origin + path, { method,
            headers: { authorization: 'Bearer native-session', 'content-type': 'application/json' },
            ...(body === undefined ? {} : { body: JSON.stringify(body) }) });
        return { status: response.status, body: await response.json() as { error: { code: string } } };
    };

    beforeAll(async () => {
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('server did not bind');
        origin = `http://127.0.0.1:${address.port}`;
    });
    beforeEach(() => {
        changed = 1; state = 'none'; insertError = undefined; handler = handlers.on;
        send.mockReset(); send.mockResolvedValue({ accepted: true });
    });
    afterAll(async () => {
        vi.useRealTimers();
        await new Promise<void>((resolve, reject) => server.close(error => (error ? reject(error) : resolve())));
    });

    it('lists a page and the archive', async () => {
        expect(await call('GET', '/notifications?filter=all&limit=3')).toEqual({ status: 200, body: list });
        expect(await call('GET', '/notifications?filter=archived')).toEqual({ status: 200, body: archived });
    });

    it('changes one or all notifications', async () => {
        const notificationId = list.items[0].id;
        expect((await call('POST', '/notifications/read', { notificationId, read: true })).body).toEqual(changes.read);
        expect((await call('POST', '/notifications/archive', { notificationId })).body).toEqual(changes.archived);
        changed = changes.readAll.updated;
        expect((await call('POST', '/notifications/read-all', {})).body).toEqual(changes.readAll);
    });

    it('describes the channels', async () => {
        expect((await call('GET', '/notifications/channels')).body).toEqual(channels.none);
        state = 'active';
        expect((await call('GET', '/notifications/channels')).body).toEqual(channels.active);
    });

    it('adds, confirms and removes an email address', async () => {
        vi.useFakeTimers({ toFake: ['Date'], now: new Date(Date.parse(email.requested.expiresAt) - 30 * 60 * 1000) });
        const requested = await call('POST', '/notifications/email', { email: 'member@example.org' });
        vi.useRealTimers();
        expect(requested).toEqual({ status: 202, body: email.requested });
        // The link a member can paste into the app.
        expect(send.mock.calls[0]![0].text).toMatch(/https:\/\/patchwork\.example\/notifications\?emailToken=[\w-]{43}$/u);
        expect((await call('POST', '/notifications/email/confirm', { token: 'fictional-token' })).body).toEqual(email.confirmed);
        expect((await call('DELETE', '/notifications/email', {})).body).toEqual(email.disabled);
    });

    it('gives the refusals in the fixture', async () => {
        const refused = async (name: string, method: string, path: string, body: unknown) => {
            const answer = await call(method, path, body);
            expect({ status: answer.status, code: answer.body.error.code }, name).toEqual(refusals[name]);
        };
        const address = { email: 'member@example.org' };
        await refused('invalidEmail', 'POST', '/notifications/email', { email: 'nope' });
        insertError = Object.assign(new Error('duplicate key'), { code: '23505' });
        await refused('emailTaken', 'POST', '/notifications/email', address);
        insertError = undefined;
        send.mockResolvedValue({ accepted: false });
        await refused('emailNotSent', 'POST', '/notifications/email', address);
        handler = handlers.off;
        await refused('emailUnavailable', 'POST', '/notifications/email', address);
        changed = 0;
        await refused('notFound', 'POST', '/notifications/read', { notificationId: list.items[0].id, read: true });
        await refused('confirmation', 'POST', '/notifications/email/confirm', { token: 'expired' });
        await refused('pushOff', 'POST', '/notifications/installations', fixture('notification-installation-fcm'));
    });
});

describe('app links fixture', () => {
    const links = fixture('app-links');
    it('uses paths the website has', async () => {
        const routes = readFileSync(new URL('../../../../apps/web/src/app/routes.ts', import.meta.url), 'utf8');
        for (const { path } of [...links.links, ...links.notifications]) {
            const pathname = new URL(path, 'https://patchwork.example').pathname;
            if (pathname.startsWith('/places/')) continue;
            expect(routes, pathname).toContain(`'${pathname}'`);
        }
    });
});
