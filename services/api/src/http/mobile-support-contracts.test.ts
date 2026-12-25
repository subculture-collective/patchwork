import { readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import type { Pool } from 'pg';
import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest';
import type { StripeGateway } from '../payments/stripe-gateway.js';
import { SupportService } from '../payments/support-service.js';
import { authenticateRequest } from './authenticated-request.js';
import { createSupportHandler } from './support-handler.js';

const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    '../../../../packages/mobile-contracts/fixtures/' + name + '.json', import.meta.url,
), 'utf8'));
const account = fixture('account-support');
const actor = 'did:plc:alice';

/** The rows the database would hold for the member in `account-support`. Nobody else has any. */
let stored = account;
const query = vi.fn(async (sql: string, params: unknown[] = []) => {
    if (sql.includes('FROM supporter_tiers t')) {
        return { rows: fixture('support-tiers').tiers.map((tier: Record<string, unknown>) => ({
            tier_key: tier.key, version: tier.version, name_key: tier.nameKey,
            description_key: tier.descriptionKey, amount_minor: tier.amountMinor,
        })) };
    }
    const own = params[0] === actor ? stored : fixture('account-support-empty');
    if (sql.includes('FROM donations d')) {
        return { rows: own.donations.map((gift: Record<string, any>) => ({
            donation_id: gift.donationId, display_name: gift.recipientName, amount_minor: gift.amountMinor,
            status: gift.status, created_at: new Date(gift.createdAt),
        })) };
    }
    if (sql.includes('SELECT s.subscription_id')) {
        return { rows: own.subscriptions.map((gift: Record<string, any>) => ({
            subscription_id: gift.subscriptionId, display_name: gift.recipientName, tier_key: gift.tierKey,
            name_key: gift.nameKey, amount_minor: gift.amountMinor, status: gift.status,
            current_period_end: new Date(gift.currentPeriodEnd), cancel_at_period_end: gift.cancelAtPeriodEnd,
        })) };
    }
    if (sql.includes('FROM donor_accounts a')) {
        return { rows: own.manageable.map((entry: Record<string, string>) => ({
            recipient_id: entry.recipientId, display_name: entry.recipientName,
        })) };
    }
    if (sql.startsWith('SELECT 1 FROM supporter_subscriptions')) return { rows: [], rowCount: own.isSupporter ? 1 : 0 };
    return { rows: [], rowCount: 0 };
});

describe('mobile gift HTTP contracts', () => {
    const servers: ReturnType<typeof createServer>[] = [];
    const serve = async (paymentsMode: 'off' | 'test') => {
        const handle = createSupportHandler({
            service: new SupportService({ query } as unknown as Pool, {} as StripeGateway, {
                paymentsMode, publicWebOrigin: 'https://patchwork.test', receipt: { mode: 'non-deductible' },
            }),
            organizations: {} as never,
            moderation: {} as never,
            authenticate: request => authenticateRequest(request, {
                resolveSession: async () => ({ did: actor }),
                resolveRole: async () => 'user',
            }),
            authenticateOptional: async () => undefined,
        });
        const server = createServer((request, response) => {
            if (!handle(request, response, new URL(request.url ?? '/', 'http://127.0.0.1'))) {
                response.writeHead(404).end();
            }
        });
        servers.push(server);
        await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('No test port');
        return async (path: string, signedIn = false) => {
            const response = await fetch(`http://127.0.0.1:${address.port}${path}`,
                signedIn ? { headers: { authorization: 'Bearer member' } } : {});
            return { status: response.status, body: await response.json() };
        };
    };
    let on: Awaited<ReturnType<typeof serve>>;
    let off: Awaited<ReturnType<typeof serve>>;
    beforeAll(async () => {
        on = await serve('test');
        off = await serve('off');
    });
    afterAll(async () => {
        await Promise.all(servers.map(server => new Promise<void>(resolve => server.close(() => resolve()))));
    });

    it('tells anyone whether giving is switched on', async () => {
        expect(await on('/support/tiers')).toEqual({ status: 200, body: fixture('support-tiers') });
        expect(await off('/support/tiers')).toEqual({ status: 200, body: fixture('support-tiers-off') });
    });

    it('shows a signed-in member their own gifts, also while giving is switched off', async () => {
        expect((await on('/account/support')).status).toBe(401);
        expect(await on('/account/support', true)).toEqual({ status: 200, body: account });
        expect(await off('/account/support', true)).toEqual({ status: 200, body: account });
        stored = fixture('account-support-empty');
        expect(await on('/account/support', true)).toEqual({ status: 200, body: stored });
    });
});
