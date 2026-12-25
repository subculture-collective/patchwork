import { createHash, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { CoordinationSchedulingService } from './coordination-scheduling-service.js';
import { CoordinationService } from './coordination-service.js';
import { authenticateOptionalRequest, authenticateRequest } from './http/authenticated-request.js';
import { createCoordinationHandler } from './http/coordination-handler.js';
import { createCoordinationSchedulingHandler } from './http/coordination-scheduling-handler.js';
import { createDiscoveryHandler } from './http/discovery-handler.js';
import { createIdempotentMutation } from './http/idempotent-mutation.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { PostgresProjectionQueryService } from './query-service.js';

const fixtureUrl = (name: string) => new URL(`../../../packages/mobile-contracts/fixtures/${name}.json`, import.meta.url);
const fixture = (name: string) => JSON.parse(readFileSync(fixtureUrl(name), 'utf8'));
const hash = (value: string) => createHash('sha256').update(value).digest('hex');
const did = (name: string) => `did:plc:fictional${name}`;
const request = `at://${did('owner')}/app.patchwork.aid.post/groceries`;
const offered = `at://${did('owner')}/app.patchwork.aid.post/blankets`;
const resource = `at://${did('pantry')}/app.patchwork.directory.resource/pantry`;
const time = '2026-12-01T12:00:00.000Z';

/** Fixed times and IDs, so a response can be compared with a fixture. An ID keeps its number across the bodies that share `ids`. */
const scrub = (body: unknown, ids: string[] = []): unknown =>
    JSON.parse(JSON.stringify(body), (key, value) => {
        // How far the whole index is, not something about this post. Other test files leave their own state behind.
        if (['latestCursor', 'observedAt', 'lagSeconds'].includes(key)) return null;
        if (key === 'expiresAt') return '2026-12-08T12:00:00.000Z';
        // The times a member chose are the point of a window, so they stay.
        if (key === 'startAt' || key === 'endAt') return value;
        if (/At$/.test(key) && typeof value === 'string') return time;
        if (typeof value !== 'string') return value;
        // Also inside an address, such as an inbox entry's `/inbox?connection=<id>`.
        return value.replace(/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}/g, id => {
            if (!ids.includes(id)) ids.push(id);
            return `00000000-0000-4000-8000-${String(ids.indexOf(id) + 1).padStart(12, '0')}`;
        });
    });
const matches = (name: string, body: unknown, ids?: string[]) => {
    expect(scrub(body, ids), name).toEqual(fixture(name));
};

describe('native offer and pickup HTTP contracts', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL, max: 5 });
    // Each token names the fictional account it signs in.
    const session = { resolveSession: async (token: string) => ({ did: did(token) }), resolveRole: async () => 'user' as const };
    const coordination = createCoordinationHandler({ service: new CoordinationService(pool),
        authenticate: incoming => authenticateRequest(incoming, session),
        executeIdempotent: createIdempotentMutation(new PostgresIdempotencyExecutor(pool)) });
    const scheduling = createCoordinationSchedulingHandler({ service: new CoordinationSchedulingService(pool),
        authenticate: incoming => authenticateRequest(incoming, session),
        executeIdempotent: createIdempotentMutation(new PostgresIdempotencyExecutor(pool)) });
    const discovery = createDiscoveryHandler({ service: new PostgresProjectionQueryService(pool),
        authenticateOptional: incoming => authenticateOptionalRequest(incoming, session) });
    let server: Server;
    let origin: string;

    const call = async (actor: string, path: string, body?: unknown, key: string = randomUUID()) => {
        const response = await fetch(origin + path, { method: body ? 'POST' : 'GET', headers: { authorization: `Bearer ${actor}`,
            'content-type': 'application/json', 'idempotency-key': key }, ...(body ? { body: JSON.stringify(body) } : {}) });
        return { status: response.status, body: await response.json() as Record<string, any> };
    };
    const refused = async (name: string, result: ReturnType<typeof call>) => {
        const { status, body } = await result;
        expect({ status, code: body.error?.code }, name).toEqual(fixture('coordination-refusals')[name]);
    };
    const respond = (actor: string, requestUri = request, key?: string) => call(actor, '/coordination/offers',
        { requestUri, note: 'I can bring groceries on Tuesday.' }, key);
    const respondId = async (actor: string, requestUri = request) => (await respond(actor, requestUri)).body.offer.id as string;
    const decide = (actor: string, offerId: string, decision: string, key?: string) =>
        call(actor, '/coordination/offer-decisions', { offerId, decision }, key);
    const capacity = (helperCapacity: number, actor = 'owner', requestUri = request) =>
        call(actor, '/coordination/pickups', { action: 'set-capacity', requestUri, helperCapacity });
    const close = () => call('owner', '/coordination/pickups', { action: 'close', requestUri: request });
    const suggest = (actor = 'owner', requestUri = request) => call(actor, '/coordination/matches',
        { requestUri, requiredLanguages: ['es'], accessibilityNeeds: ['wheelchair-accessible'] });
    const post = (actor: string) => call(actor, `/query/aid-post?uri=${encodeURIComponent(request)}`);

    beforeAll(async () => {
        server = createServer((incoming, response) => {
            const url = new URL(incoming.url!, 'http://localhost');
            if (!coordination(incoming, response, url) && !scheduling(incoming, response, url) &&
                !discovery(incoming, response, url)) response.writeHead(404).end();
        });
        server.listen(0, '127.0.0.1'); await once(server, 'listening');
        const address = server.address(); if (!address || typeof address === 'string') throw new Error('address');
        origin = `http://127.0.0.1:${address.port}`;
    });
    const clear = () => pool.query(`TRUNCATE activity_inbox_items, coordination_offer_events, coordination_connections,
        coordination_offers, verification_applications, organization_resource_stewardships, organizations,
        volunteer_private_profiles, indexer_volunteer_profile_projections, indexer_aid_post_projections,
        indexer_directory_resource_projections, request_assignment_events, request_transition_events, request_workflows,
        user_blocks, account_deactivations, moderation_queue_items, http_idempotency_commands RESTART IDENTITY CASCADE`);
    beforeEach(async () => {
        await clear();
        for (const [uri, type, title] of [[request, 'request', 'Groceries needed'], [offered, 'offer', 'Warm blankets to share']]) {
            await pool.query(`INSERT INTO request_workflows (post_uri, requester_did, current_status, create_command_id, created_at,
                updated_at, post_type) VALUES ($1, $2, 'open', $1, $3, $3, $4)`, [uri, did('owner'), time, type]);
            await pool.query(`INSERT INTO indexer_aid_post_projections (uri, collection, cid, revision, author_did_hash, title,
                description, category, urgency, status, searchable_text, latitude, longitude, precision_km, record_created_at,
                record_updated_at, source_cursor, source_event_id, projected_at, post_type)
                VALUES ($1, 'app.patchwork.aid.post', 'fictional-cid', 'rev-1', $2, $3, 'Fictional text for native contract tests.',
                'food', 'high', 'open', 'fictional', 41.9, -87.65, 2, $4, $4, 1, $1, $4, $5)`,
            [uri, hash(did('owner')), title, time, type]);
        }
        for (const name of ['helper', 'second', 'third']) {
            await pool.query(`INSERT INTO indexer_volunteer_profile_projections (uri, collection, cid, revision, author_did_hash,
                display_name, capabilities, availability, contact_preference, skills, languages, service_area_label,
                no_permanent_address, latitude, longitude, precision_km, searchable_text, record_created_at, record_updated_at,
                source_cursor, source_event_id, projected_at) VALUES ($1, 'app.patchwork.volunteer.profile', 'fictional-cid', 'rev-1',
                $2, 'Private name', '["food-delivery"]', 'within-24h', 'chat-only', '["wheelchair-accessible"]', $4, 'North side',
                FALSE, 41.91, -87.66, 2, 'fictional', $3, $3, 1, $1, $3)`,
            [`at://${did(name)}/app.patchwork.volunteer.profile/main`, hash(did(name)), time,
                JSON.stringify(name === 'helper' ? ['en', 'es'] : ['en'])]);
        }
        await pool.query(`INSERT INTO volunteer_private_profiles (did, availability_windows, matching_preferences, created_at, updated_at)
            VALUES ($1, '[]', '{"preferredCategories":["food"],"maxDistanceKm":25}', $2, $2)`, [did('helper'), time]);
    });
    afterAll(async () => {
        await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
        await clear();
        await pool.end();
    });

    it('answers a post once, even when the first answer was lost', async () => {
        const detail = await post('helper');
        expect(detail.status).toBe(200);
        matches('coordination-post', detail.body);
        const key = randomUUID();
        const sent = await respond('helper', request, key);
        expect(sent.status).toBe(201);
        matches('coordination-offer-sent', sent.body);
        expect(await respond('helper', request, key)).toEqual(sent);
        await refused('alreadyAnswered', respond('helper'));
        matches('coordination-responder', (await call('helper', '/coordination/mine')).body);
        const withdrawn = await decide('helper', sent.body.offer.id, 'cancel');
        expect(withdrawn).toMatchObject({ status: 200, body: { offer: { status: 'cancelled' }, connection: null } });
        // The owner still had it on screen.
        await refused('noLongerWaiting', decide('owner', sent.body.offer.id, 'accept'));
    });

    it('says why someone may not answer', async () => {
        await refused('ownRequest', respond('owner'));
        await refused('ownOffer', respond('owner', offered));
        await refused('noVolunteerProfile', respond('neighbor'));
        // Asking for something offered needs no profile.
        expect((await respond('neighbor', offered)).status).toBe(201);
        await refused('missingPost', respond('helper', request + '-missing'));
        await pool.query(`INSERT INTO moderation_queue_items (subject_uri, queue_id, subject_type, latest_reason, visibility)
            VALUES ($1, $1, 'aid-post', 'fictional', 'suspended')`, [request]);
        await refused('underReview', respond('helper'));
        await pool.query('DELETE FROM moderation_queue_items');
        await pool.query(`INSERT INTO account_deactivations (did_hash, command_id, result, requested_at, retention_until)
            VALUES ($1, 'fictional', '{}', NOW(), NOW() + INTERVAL '30 days')`, [hash(did('owner'))]);
        await refused('otherDeactivated', respond('helper'));
        await pool.query('DELETE FROM account_deactivations');
        await pool.query("UPDATE indexer_aid_post_projections SET record_origin = 'synthetic', seed_version = 'fictional-v1' WHERE uri = $1", [request]);
        await refused('examplePost', respond('helper'));
        await pool.query("UPDATE indexer_aid_post_projections SET record_origin = 'visitor-created', seed_version = NULL WHERE uri = $1", [request]);
        await pool.query("UPDATE request_workflows SET current_status = 'resolved' WHERE post_uri = $1", [request]);
        await refused('closedPost', respond('helper'));
        expect((await pool.query('SELECT 1 FROM coordination_offers WHERE request_uri = $1', [request])).rowCount).toBe(0);
    });

    it('takes a block into account for the post, the list, an answer and a decision', async () => {
        const waiting = await respondId('helper');
        await pool.query(`INSERT INTO user_blocks (command_id, blocker_did, subject_did, retention_until, created_at)
            VALUES ('fictional', $1, $2, NOW() + INTERVAL '30 days', NOW())`, [did('owner'), did('helper')]);
        await refused('hiddenPost', post('helper'));
        expect((await call('owner', '/coordination/mine')).body.offers).toEqual([]);
        await refused('blocked', decide('owner', waiting, 'accept'));
        await refused('blocked', respond('helper', offered));
    });

    it('fills a pickup once, keeps the rest waiting and refuses the last place to the loser of a race', async () => {
        const saved = await capacity(2);
        expect(saved.status).toBe(200);
        matches('coordination-pickup-saved', saved.body);
        const [first, second, third] = [await respondId('helper'), await respondId('second'), await respondId('third')];
        const key = randomUUID();
        const accepted = await decide('owner', first, 'accept', key);
        expect(accepted.status).toBe(200);
        matches('coordination-offer-accepted', accepted.body);
        // A lost answer comes back with its key, and the same decision under a new key makes no second arrangement.
        expect(await decide('owner', first, 'accept', key)).toEqual(accepted);
        expect((await decide('owner', first, 'accept')).body).toEqual(accepted.body);
        matches('coordination-owner', (await call('owner', '/coordination/mine')).body);
        await refused('tooFewPlaces', capacity(0));
        await refused('activeHelpers', close());
        const race = await Promise.all([decide('owner', second, 'accept'), decide('owner', third, 'accept')]);
        expect(race.map(({ status }) => status).sort()).toEqual([200, 409]);
        await refused('pickupFull', Promise.resolve(race.find(({ status }) => status === 409)!));
        await refused('belowCommitments', capacity(1));
        expect((await pool.query("SELECT 1 FROM coordination_connections WHERE status = 'active'")).rowCount).toBe(2);
        const loser = race[0].status === 409 ? second : third;
        expect((await call('owner', '/coordination/mine')).body.offers.find((offer: any) => offer.id === loser).status).toBe('pending');
        await capacity(3);
        await refused('alreadyHelping', decide('owner', await respondId('helper'), 'accept'));
    });

    it('closes the other offers when a request takes one helper', async () => {
        const [first, second] = [await respondId('helper'), await respondId('second')];
        await refused('notYours', decide('third', first, 'accept'));
        await refused('notConfigured', close());
        const race = await Promise.all([decide('owner', first, 'accept'), decide('owner', second, 'accept')]);
        expect(race.map(({ status }) => status).sort()).toEqual([200, 409]);
        await refused('noLongerWaiting', Promise.resolve(race.find(({ status }) => status === 409)!));
        await refused('closedPost', respond('third'));
        await refused('requestClosedToSuggestions', suggest());
    });

    it('stores an expired offer as expired under the key that found it', async () => {
        const waiting = await respondId('helper');
        await pool.query("UPDATE coordination_offers SET offered_at = NOW() - INTERVAL '8 days', expires_at = NOW() - INTERVAL '1 day'");
        const key = randomUUID();
        await refused('expired', decide('owner', waiting, 'accept', key));
        await refused('expired', decide('owner', waiting, 'accept', key));
        await refused('noLongerWaiting', decide('owner', waiting, 'accept'));
    });

    it('shows each side its activity and lets only them settle an accepted connection', async () => {
        const offerId = await respondId('helper');
        const connectionId = (await decide('owner', offerId, 'accept')).body.connection.id as string;
        const change = (actor: string, action: string, key?: string) =>
            call(actor, '/coordination/connections', { connectionId, action }, key);
        // The bodies share their IDs, so an app's tests can follow one from the list to the entry.
        const ids: string[] = [];
        matches('inbox-mine', (await call('owner', '/coordination/mine')).body, ids);
        await refused('notParticipant', change('third', 'cancel'));
        const key = randomUUID();
        const completed = await change('owner', 'complete', key);
        expect(completed.status).toBe(200);
        matches('inbox-connection-completed', completed.body, ids);
        // A lost answer comes back with its key, and asking again under a new key is still a success.
        expect(await change('owner', 'complete', key)).toEqual(completed);
        expect((await change('owner', 'complete')).status).toBe(200);
        await refused('notActive', change('helper', 'cancel'));
        const inbox = await call('owner', '/inbox');
        expect(inbox.status).toBe(200);
        matches('inbox', inbox.body, ids);
        const itemId = inbox.body.items[0].id as string;
        await refused('notYourEntry', call('helper', '/inbox/read', { itemId }));
        const read = await call('owner', '/inbox/read', { itemId });
        expect(read.status).toBe(200);
        matches('inbox-read', read.body, ids);
        expect((await call('owner', '/inbox?unread=true')).body).toMatchObject({ unread: 1, items: [{ type: 'offer' }] });
        // Someone else sees none of it.
        expect((await call('third', '/inbox')).body).toEqual({ items: [], unread: 0 });
    });

    it('refuses to settle a connection that is past its thirty days', async () => {
        const connectionId = (await decide('owner', await respondId('helper'), 'accept')).body.connection.id as string;
        await pool.query("UPDATE coordination_connections SET accepted_at = NOW() - INTERVAL '31 days'");
        await refused('connectionExpired', call('helper', '/coordination/connections', { connectionId, action: 'complete' }));
    });

    it('lets the two sides of a connection agree a time, and says why not', async () => {
        await capacity(2);
        const connect = async (helper: string) =>
            (await decide('owner', await respondId(helper), 'accept')).body.connection.id as string;
        const [first, second] = [await connect('helper'), await connect('second')];
        // The hour New York repeats, far enough ahead to stay in the future: 01:30 to 01:30 is one hour.
        const window = { connectionId: first, startAt: '2099-11-01T01:30:00-04:00',
            endAt: '2099-11-01T01:30:00-05:00', timezone: 'America/New_York' };
        const propose = (actor: string, body: object = window, key?: string) => call(actor, '/coordination/windows', body, key);
        const answer = (actor: string, action: string, expectedVersion: number, connectionId = first, key?: string) =>
            call(actor, '/coordination/window-decisions', { connectionId, action, expectedVersion }, key);
        const no = async (name: string, result: ReturnType<typeof call>) => {
            const { status, body } = await result;
            expect({ status, code: body.error?.code }, name).toEqual(fixture('scheduling-refusals')[name]);
        };
        const ids: string[] = [];

        const key = randomUUID();
        const proposed = await propose('helper', window, key);
        expect(proposed.status).toBe(201);
        matches('scheduling-proposed', proposed.body, ids);
        expect(await propose('helper', window, key)).toEqual(proposed);
        const listed = await call('owner', '/coordination/windows');
        expect(listed.status).toBe(200);
        matches('scheduling-windows', listed.body, ids);
        expect((await call('third', '/coordination/windows')).body).toEqual({ windows: [] });
        await no('notRecipient', answer('helper', 'accept', 1));
        await no('notYourTurn', propose('helper', { ...window, expectedVersion: 1 }));
        await no('notParticipant', answer('third', 'accept', 1));
        await no('stale', propose('owner'));
        await no('notConfirmed', answer('owner', 'cancel', 1));
        // 02:30 does not happen on the night the clocks jump forward.
        await no('offsetMismatch', propose('owner', { ...window, startAt: '2099-03-08T02:30:00-05:00',
            endAt: '2099-03-08T04:00:00-04:00', expectedVersion: 1 }));
        await no('unknownZone', propose('owner', { ...window, timezone: 'Fiction/Nowhere', expectedVersion: 1 }));
        await no('past', propose('owner', { ...window, startAt: '2020-01-01T10:00:00-05:00',
            endAt: '2020-01-01T11:00:00-05:00', expectedVersion: 1 }));

        const acceptKey = randomUUID();
        const confirmed = await answer('owner', 'accept', 1, first, acceptKey);
        expect(confirmed.status).toBe(200);
        matches('scheduling-confirmed', confirmed.body, ids);
        // A lost answer comes back with its key. The same decision under a new key is out of date.
        expect(await answer('owner', 'accept', 1, first, acceptKey)).toEqual(confirmed);
        await no('stale', answer('owner', 'accept', 1));
        await no('notPending', answer('owner', 'accept', 2));
        await no('notProposable', propose('owner', { ...window, expectedVersion: 2 }));

        expect((await propose('second', { ...window, connectionId: second })).status).toBe(201);
        await no('conflict', answer('owner', 'accept', 1, second));
        await pool.query("UPDATE coordination_windows SET proposal_expires_at = NOW() - INTERVAL '1 day' WHERE connection_id = $1", [second]);
        await no('expired', answer('owner', 'accept', 1, second));

        // A connection that may not be shown is missing from the list, and the member's other one stays.
        const shown = async () => (await call('owner', '/coordination/windows')).body.windows
            .map((row: { connectionId: string }) => row.connectionId);
        expect((await shown()).sort()).toEqual([first, second].sort());
        await pool.query(`INSERT INTO user_blocks (command_id, blocker_did, subject_did, retention_until, created_at)
            VALUES ('fictional', $1, $2, NOW() + INTERVAL '30 days', NOW())`, [did('owner'), did('second')]);
        expect(await shown()).toEqual([first]);
        await no('blocked', answer('owner', 'decline', 1, second));
        await pool.query('DELETE FROM user_blocks');
        await pool.query(`INSERT INTO account_deactivations (did_hash, command_id, result, requested_at, retention_until)
            VALUES ($1, 'fictional', '{}', NOW(), NOW() + INTERVAL '30 days')`, [hash(did('second'))]);
        expect(await shown()).toEqual([first]);
        await no('otherDeactivated', answer('owner', 'decline', 1, second));
        await pool.query('DELETE FROM account_deactivations');
        await pool.query(`INSERT INTO moderation_queue_items (subject_uri, queue_id, subject_type, latest_reason, visibility)
            VALUES ($1, $1, 'aid-post', 'fictional', 'suspended')`, [request]);
        expect(await shown()).toEqual([]);
        await no('underReview', answer('owner', 'cancel', 2));
        await pool.query('DELETE FROM moderation_queue_items');

        const cancelled = await answer('owner', 'cancel', 2);
        expect(cancelled.status).toBe(200);
        matches('scheduling-cancelled', cancelled.body, ids);
        // Only the one who cancelled may start again.
        await no('notYourTurn', propose('helper', { ...window, expectedVersion: 3 }));
        expect((await propose('owner', { ...window, expectedVersion: 3 })).body.window)
            .toMatchObject({ status: 'proposed', version: 4, canPropose: false });
        await call('owner', '/coordination/connections', { connectionId: second, action: 'cancel' });
        await no('notActive', answer('owner', 'decline', 1, second));
    });

    it('keeps each outcome to the member who recorded it, one for each completed connection', async () => {
        await capacity(2);
        const settle = (connectionId: string, action: string) => call('owner', '/coordination/connections', { connectionId, action });
        const first = (await decide('owner', await respondId('helper'), 'accept')).body.connection.id as string;
        const second = (await decide('owner', await respondId('second'), 'accept')).body.connection.id as string;
        const outcome = { connectionId: first, outcome: 'partially-successful', rating: 3,
            comment: 'Half of the fictional groceries arrived.', tags: ['safety-concern'] };
        const record = (actor: string, body: object = outcome, key?: string) => call(actor, '/outcomes', body, key);
        const no = async (name: string, result: ReturnType<typeof call>) => {
            const { status, body } = await result;
            expect({ status, code: body.error?.code }, name).toEqual(fixture('outcome-refusals')[name]);
        };
        await no('notCompleted', record('owner'));
        await settle(first, 'complete');
        await no('notParticipant', record('third'));
        await no('missing', record('owner', { ...outcome, connectionId: randomUUID() }));
        await no('invalid', record('owner', { ...outcome, rating: 6 }));

        const ids: string[] = [];
        const key = randomUUID();
        const recorded = await record('owner', outcome, key);
        expect(recorded.status).toBe(201);
        matches('outcome-recorded', recorded.body, ids);
        // A lost answer comes back with its key. Other words under that key, or a second outcome, change nothing.
        expect(await record('owner', outcome, key)).toEqual(recorded);
        await no('keyReused', record('owner', { ...outcome, rating: 4 }, key));
        await no('alreadyRecorded', record('owner', { ...outcome, rating: 4 }));
        const mine = await call('owner', '/outcomes/mine');
        expect(mine.status).toBe(200);
        matches('outcomes-mine', mine.body, ids);
        // Nobody else reads it, and the moderator's case leaves out the comment and both people.
        for (const actor of ['helper', 'second', 'third']) {
            expect((await call(actor, '/outcomes/mine')).body).toEqual({ feedback: [] });
        }
        const cases = JSON.stringify((await pool.query('SELECT * FROM moderation_queue_items')).rows);
        expect(cases).toContain('outcome-safety-concern');
        expect(cases).not.toMatch(/fictional groceries|fictionalowner|fictionalhelper/);

        // The other helper's place stays as it was, and so does the post.
        const after = (await call('owner', '/coordination/mine')).body;
        expect(after.connections.find((connection: any) => connection.id === second).status).toBe('active');
        expect(after.pickups.find((pickup: any) => pickup.requestUri === request)).toMatchObject({ active: 1, status: 'assigned' });

        // A block by either of them, or the owner's account being marked closed, does not stop the helper.
        const block = (blocker: string, blocked: string) => pool.query(`INSERT INTO user_blocks (command_id, blocker_did,
            subject_did, retention_until, created_at) VALUES ('fictional', $1, $2, NOW() + INTERVAL '30 days', NOW())`,
        [did(blocker), did(blocked)]);
        const deactivate = (actor: string) => pool.query(`INSERT INTO account_deactivations (did_hash, command_id, result,
            requested_at, retention_until) VALUES ($1, 'fictional', '{}', NOW(), NOW() + INTERVAL '30 days')`, [hash(did(actor))]);
        // Everything the owner can read, and everything waiting to be sent to them.
        const toldOwner = async () => [
            (await call('owner', '/coordination/mine')).body, (await call('owner', '/inbox')).body,
            (await call('owner', '/outcomes/mine')).body,
            (await pool.query('SELECT * FROM activity_inbox_items WHERE recipient_did = $1 ORDER BY item_id', [did('owner')])).rows,
            (await pool.query('SELECT * FROM notification_intents WHERE recipient_did = $1 ORDER BY notification_id', [did('owner')])).rows,
        ];
        for (const [name, leave] of [['the owner blocked', () => block('owner', 'helper')],
            ['the helper blocked', () => block('helper', 'owner')], ['the owner deactivated', () => deactivate('owner')]] as const) {
            await pool.query('DELETE FROM coordination_outcome_feedback WHERE submitter_did = $1', [did('helper')]);
            await leave();
            // Both still see the completed connection, where the apps show the outcome form.
            for (const actor of ['helper', 'owner']) {
                expect((await call(actor, '/coordination/mine')).body.connections, name)
                    .toContainEqual(expect.objectContaining({ id: outcome.connectionId, status: 'completed' }));
            }
            const before = await toldOwner();
            const flagged = await record('helper');
            expect(flagged, name).toMatchObject({ status: 201, body: { safetyEscalated: true } });
            expect(await toldOwner(), name).toEqual(before);
            await pool.query('DELETE FROM user_blocks');
            await pool.query('DELETE FROM account_deactivations');
        }
        // The owner's case from above, and one for each of the helper's three.
        expect((await pool.query(`SELECT 1 FROM moderation_queue_items q
            JOIN moderation_notification_events n USING (subject_uri)`)).rowCount).toBe(4);
        // An active connection still goes away for both.
        await block('second', 'owner');
        for (const actor of ['second', 'owner']) {
            expect((await call(actor, '/coordination/mine')).body.connections.map((connection: any) => connection.id)).not.toContain(second);
        }
        await pool.query('DELETE FROM user_blocks');
        await deactivate('helper');
        await no('ownDeactivated', record('helper'));
        await pool.query('DELETE FROM account_deactivations');
        await settle(second, 'cancel');
        await no('cancelled', record('owner', { ...outcome, connectionId: second }));
    });

    it('explains suggestions without names, scores of people or assignment', async () => {
        const organization = randomUUID();
        await pool.query(`INSERT INTO organizations (organization_id, slug, name, description, origin, non_endorsement_label,
            created_by_did, created_at, updated_at) VALUES ($1, 'fictional', 'Fictional Pantry', '', 'visitor-created', '', $2, $3, $3)`, [organization, did('pantry'), time]);
        await pool.query(`INSERT INTO indexer_directory_resource_projections (uri, collection, author_did_hash, name, service_area,
            category, verification_status, contact, searchable_text, operational_status, record_created_at, record_updated_at,
            source_cursor, source_event_id, record_origin) VALUES ($1, 'app.patchwork.directory.resource', $2, 'Fictional Pantry',
            'North side', 'food-bank', 'unverified', '{"url":"https://pantry.example.test"}', 'fictional', 'open', NOW(), NOW(), 1, $1, 'visitor-created')`,
        [resource, hash(did('pantry'))]);
        await pool.query(`INSERT INTO organization_resource_stewardships (stewardship_id, organization_id, resource_uri, steward_did,
            status, last_reconfirmed_at, reconfirm_due_at, created_at, updated_at)
            VALUES ($1, $2, $3, $4, 'active', NOW(), NOW() + INTERVAL '90 days', NOW(), NOW())`,
        [randomUUID(), organization, resource, did('pantry')]);
        await pool.query(`INSERT INTO verification_applications (application_id, applicant_did, subject_type, organization_id,
            subject_ref, status, submitted_at, decided_at, expires_at, updated_at)
            VALUES ($1, $2, 'resource', $3, $4, 'approved', NOW(), NOW(), NOW() + INTERVAL '1 year', NOW())`,
        [randomUUID(), did('pantry'), organization, resource]);
        const suggested = await suggest();
        expect(suggested.status).toBe(200);
        expect(JSON.stringify(suggested.body)).not.toMatch(/fictionalhelper|Private name/);
        matches('coordination-suggestions', suggested.body);
        await refused('suggestionsNotYours', suggest('helper'));
        await refused('suggestionsForOffers', suggest('owner', offered));
        await refused('placesForOffers', capacity(2, 'owner', offered));
        await refused('placesNotYours', capacity(2, 'helper'));
        await pool.query("UPDATE indexer_aid_post_projections SET status = 'in-progress' WHERE uri = $1", [request]);
        await refused('requestNotPublic', suggest());
    });
});
