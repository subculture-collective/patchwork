import { createAuthorizationContext } from './authorization-guard.js';
import { createLifecycleService } from './lifecycle-service.js';
import { createHash, randomUUID } from 'node:crypto';
import {lookupCountyArea} from '@patchwork/at-lexicons';
import { readFile } from 'node:fs/promises';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';
import { Pool } from 'pg';
import { afterAll, beforeEach, describe, expect, it } from 'vitest';
import { AccountPrivacyService } from './account-privacy-service.js';
import { CoordinationService } from './coordination-service.js';
import { PostgresLifecycleRepository } from './db/lifecycle-repository.js';

const databaseUrl = process.env.TEST_DATABASE_URL;
const requesterDid = 'did:plc:coordination-requester';
const helperDid = 'did:plc:coordination-helper';
const requestUri =
    `at://${requesterDid}/app.patchwork.aid.post/groceries`;
const secondRequestUri =
    `at://${requesterDid}/app.patchwork.aid.post/transport`;
const profileUri =
    `at://${helperDid}/app.patchwork.volunteer.profile/main`;
const hash = (value: string) =>
    createHash('sha256').update(value).digest('hex');

describe('CoordinationService PostgreSQL boundary', () => {
    const pool = new Pool({ connectionString: databaseUrl });

    it('rejects real offers involving an example request or volunteer before creating notifications', async () => {
        const service = new CoordinationService(pool);
        await pool.query("UPDATE indexer_aid_post_projections SET record_origin = 'synthetic', seed_version = 'candidate-test-v1' WHERE uri = $1", [requestUri]);
        await expect(service.createOffer(helperDid, { requestUri, note: 'I can help.' })).rejects.toMatchObject({ code: 'DEMO_COORDINATION_FORBIDDEN' });
        await pool.query("UPDATE indexer_aid_post_projections SET record_origin = 'visitor-created', seed_version = NULL WHERE uri = $1", [requestUri]);
        await pool.query("UPDATE indexer_volunteer_profile_projections SET record_origin = 'synthetic', seed_version = 'candidate-test-v1' WHERE uri = $1", [profileUri]);
        await expect(service.createOffer(helperDid, { requestUri, note: 'I can help.' })).rejects.toMatchObject({ code: 'DEMO_COORDINATION_FORBIDDEN' });
        expect(Number((await pool.query('SELECT count(*) AS count FROM coordination_offers')).rows[0].count)).toBe(0);
        expect(Number((await pool.query('SELECT count(*) AS count FROM activity_inbox_items')).rows[0].count)).toBe(0);
    });

    beforeEach(async () => {
        await pool.query(
            `TRUNCATE moderation_notification_events,
                      coordination_outcome_feedback,
                      activity_inbox_items,
                      coordination_offer_events,
                      coordination_connections,
                      coordination_offers,
                      verification_audit_events,
                      verification_appeals,
                      verification_decisions,
                      verification_evidence_metadata,
                      verification_applications,
                      organization_notification_events,
                      organization_audit_events,
                      organization_resource_stewardships,
                      organization_invitations,
                      organization_memberships,
                      organizations,
                      volunteer_private_profiles,
                      indexer_volunteer_profile_projections,
                      indexer_aid_post_projections,
                      request_handoff_events,
                      request_assignment_events,
                      request_transition_events,
                      request_workflows,
                      user_blocks,
                      account_deactivations,
                      moderation_audit_records,
                      moderation_queue_items
             RESTART IDENTITY CASCADE`,
        );
        const now = new Date('2026-01-01T12:00:00.000Z');
        await pool.query(
            `INSERT INTO request_workflows (
                post_uri, requester_did, current_status,
                create_command_id, created_at, updated_at
             ) VALUES
                ($1, $3, 'open', 'coordination-request-one', $4, $4),
                ($2, $3, 'open', 'coordination-request-two', $4, $4)`,
            [requestUri, secondRequestUri, requesterDid, now],
        );
        await pool.query(
            `INSERT INTO indexer_aid_post_projections (
                uri, collection, cid, revision, author_did_hash,
                title, description, category, urgency, status,
                searchable_text, latitude, longitude, precision_km,
                record_created_at, record_updated_at, source_cursor,
                source_event_id, projected_at
             ) VALUES
                ($1, 'app.patchwork.aid.post', 'request-cid-1', 'rev-1',
                 $3, 'Groceries needed', 'Weekly groceries', 'food',
                 'high', 'open', 'groceries needed weekly', 41.9, -87.65,
                 2, $4, $4, 1, 'coordination-request-event-1', $4),
                ($2, 'app.patchwork.aid.post', 'request-cid-2', 'rev-2',
                 $3, 'Accessible ride', 'Ride to an appointment',
                 'transport', 'medium', 'open', 'accessible ride', 41.9,
                 -87.65, 2, $4, $4, 2,
                 'coordination-request-event-2', $4)`,
            [requestUri, secondRequestUri, hash(requesterDid), now],
        );
        await pool.query(
            `INSERT INTO indexer_volunteer_profile_projections (
                uri, collection, cid, revision, author_did_hash,
                display_name, bio, capabilities, availability,
                contact_preference, skills, languages, service_area_label,
                no_permanent_address, latitude, longitude, precision_km,
                searchable_text, record_created_at, record_updated_at,
                source_cursor, source_event_id, projected_at
             ) VALUES (
                $1, 'app.patchwork.volunteer.profile', 'helper-cid',
                'helper-rev', $2, 'Private Helper Name', NULL,
                '["food-delivery","transport"]', 'within-24h', 'chat-only',
                '["wheelchair-accessible"]', '["en","es"]', 'North side',
                FALSE, 41.91, -87.66, 2, 'private helper name food transport',
                $3, $3, 3, 'coordination-helper-event', $3
             )`,
            [profileUri, hash(helperDid), now],
        );
        await pool.query(
            `INSERT INTO volunteer_private_profiles (
                did, contact_email, contact_phone, availability_windows,
                matching_preferences, created_at, updated_at
             ) VALUES (
                $1, NULL, NULL, '["weekdays"]',
                '{"preferredCategories":["food","transport"],
                  "preferredUrgencies":["medium","high"],
                  "maxDistanceKm":25,"acceptsLateNight":false}',
                $2, $2
             )`,
            [helperDid, now],
        );
        await pool.query(
            `INSERT INTO verification_applications (
                application_id, applicant_did, subject_type,
                organization_id, subject_ref, status, submitted_at,
                decided_at, expires_at, revoked_at, updated_at
             ) VALUES (
                '11111111-1111-4111-8111-111111111111', $1,
                'volunteer', NULL, $1, 'approved', $2, $2,
                $2::timestamptz + INTERVAL '1 year', NULL, $2
             )`,
            [helperDid, now],
        );
    });

    afterAll(async () => pool.end());

    const pickupTime = new Date('2026-02-01T12:00:00Z');
    const extraHelper = async (suffix: string) => {
        const did = `did:plc:pickup-${suffix}`;
        await pool.query(`INSERT INTO indexer_volunteer_profile_projections
            SELECT (jsonb_populate_record(NULL::indexer_volunteer_profile_projections, to_jsonb(p) || jsonb_build_object(
                'uri',$2::text,'author_did_hash',$3::text,'source_event_id',$4::text))).*
            FROM indexer_volunteer_profile_projections p WHERE uri=$1`,
            [profileUri,`at://${did}/app.patchwork.volunteer.profile/main`,hash(did),`pickup-${suffix}`]);
        return did;
    };
    const offerFor = async (service: CoordinationService, did: string) =>
        ((await service.createOffer(did,{requestUri,note:`Private note for ${did}`},pickupTime)) as {offer:{id:string}}).offer.id;
    const accept = async (service: CoordinationService, offerId: string) =>
        ((await service.decideOffer(requesterDid,{offerId,decision:'accept'},pickupTime)) as {connection:{id:string}}).connection.id;

    it('lets neighbors ask for an offer, conceals them until one is accepted and closes the rest', async () => {
        const service = new CoordinationService(pool);
        const offerUri = secondRequestUri;
        const askerDid = 'did:plc:offer-asker-without-profile';
        await pool.query("UPDATE request_workflows SET post_type = 'offer' WHERE post_uri = $1", [offerUri]);
        await pool.query("UPDATE indexer_aid_post_projections SET post_type = 'offer' WHERE uri = $1", [offerUri]);
        await expect(service.createOffer(requesterDid, { requestUri: offerUri, note: null }, pickupTime))
            .rejects.toMatchObject({ code: 'SELF_ASK_FORBIDDEN' });
        // Asking does not need a volunteer profile; offering help on a request still does.
        await expect(service.createOffer(askerDid, { requestUri, note: null }, pickupTime))
            .rejects.toMatchObject({ code: 'ACTIVE_VOLUNTEER_PROFILE_REQUIRED' });
        const ask = (did: string) => service.createOffer(did, { requestUri: offerUri, note: "I could pick it up Tuesday." }, pickupTime) as Promise<{ offer: { id: string } }>;
        const first = (await ask(askerDid)).offer.id;
        const second = (await ask(helperDid)).offer.id;
        await expect(ask(askerDid)).rejects.toMatchObject({ code: 'OFFER_ALREADY_OPEN', message: 'You already asked for this offer.' });

        const posterView = await service.listMine(requesterDid, pickupTime) as { offers: Record<string, unknown>[] };
        expect(posterView.offers).toHaveLength(2);
        for (const offer of posterView.offers) {
            expect(offer).toMatchObject({ postType: 'offer', direction: 'received', status: 'pending' });
            expect(offer).not.toHaveProperty('helperDid');
        }
        expect(JSON.stringify(posterView)).not.toContain(askerDid);
        expect(await service.listInbox(requesterDid)).toMatchObject({ items: expect.arrayContaining([
            expect.objectContaining({ title: 'Someone asked for your offer' }),
        ]) });

        // Two acceptances race: exactly one wins and the other ask is closed with a notice.
        const results = await Promise.allSettled([first, second].map(offerId =>
            service.decideOffer(requesterDid, { offerId, decision: 'accept' }, pickupTime)));
        expect(results.filter(result => result.status === 'fulfilled')).toHaveLength(1);
        expect(results.find(result => result.status === 'rejected')).toMatchObject({ reason: { code: 'OFFER_NOT_PENDING' } });
        const connections = await pool.query('SELECT helper_did FROM coordination_connections WHERE request_uri = $1', [offerUri]);
        expect(connections.rows).toHaveLength(1);
        const winner = connections.rows[0].helper_did as string;
        const loser = winner === askerDid ? helperDid : askerDid;
        expect(await service.listInbox(winner)).toMatchObject({ items: expect.arrayContaining([
            expect.objectContaining({ title: 'Ask accepted' }),
        ]) });
        expect(await service.listInbox(loser)).toMatchObject({ items: expect.arrayContaining([
            expect.objectContaining({ title: 'Ask closed', summary: 'The poster accepted someone else for this offer.' }),
        ]) });
        const winnerView = await service.listMine(winner, pickupTime) as { connections: Record<string, unknown>[] };
        expect(winnerView.connections).toEqual([expect.objectContaining({ postType: 'offer', counterpartDid: requesterDid })]);

        await expect(service.updatePickup(requesterDid, { action: 'set-capacity', requestUri: offerUri, helperCapacity: 3 }, pickupTime))
            .rejects.toMatchObject({ code: 'PICKUP_NOT_FOR_OFFERS' });
        await expect(service.matchRequest(requesterDid, { requestUri: offerUri, requiredLanguages: [], accessibilityNeeds: [] }, pickupTime))
            .rejects.toMatchObject({ code: 'MATCH_NOT_FOR_OFFERS' });
    });

    it('keeps offers out of pickups and registers late workflows with the projected type', async () => {
        await pool.query("UPDATE request_workflows SET post_type = 'offer' WHERE post_uri = $1", [secondRequestUri]);
        const mine = await new CoordinationService(pool).listMine(requesterDid, pickupTime) as { pickups: { requestUri: string }[] };
        expect(mine.pickups.map(pickup => pickup.requestUri)).toEqual([requestUri]);
        await pool.query('DELETE FROM request_workflows WHERE post_uri = $1', [secondRequestUri]);
        await pool.query("UPDATE indexer_aid_post_projections SET post_type = 'offer' WHERE uri = $1", [secondRequestUri]);
        await new PostgresLifecycleRepository(pool).register({ commandId: 'register-late-offer', postUri: secondRequestUri,
            requesterDid, createdAt: pickupTime.toISOString() });
        expect((await pool.query('SELECT post_type FROM request_workflows WHERE post_uri = $1', [secondRequestUri])).rows)
            .toEqual([{ post_type: 'offer' }]);
    });

    it('refuses asks from an account under a hold or with moderator-hidden posts', async () => {
        const service = new CoordinationService(pool);
        const askerDid = 'did:plc:offer-asker-moderated';
        await pool.query("UPDATE request_workflows SET post_type = 'offer' WHERE post_uri = $1", [secondRequestUri]);
        for (const [subject, visibility] of [[askerDid, 'visible'], [`at://${askerDid}/app.patchwork.aid.post/hidden`, 'suspended']] as const) {
            await pool.query(`INSERT INTO moderation_queue_items (subject_uri, queue_id, subject_type, latest_reason, visibility)
                VALUES ($1, $1, 'other', 'ask-test', $2)`, [subject, visibility]);
            await expect(service.createOffer(askerDid, { requestUri: secondRequestUri, note: null }, pickupTime))
                .rejects.toMatchObject({ code: 'COORDINATION_QUARANTINED' });
            await pool.query('DELETE FROM moderation_queue_items');
        }
        await pool.query(`INSERT INTO moderation_queue_items (subject_uri, queue_id, subject_type, latest_reason)
            VALUES ($1, $1, 'aid-post', 'reported but not actioned')`, [`at://${askerDid}/app.patchwork.aid.post/reported`]);
        await expect(service.createOffer(askerDid, { requestUri: secondRequestUri, note: null }, pickupTime))
            .resolves.toMatchObject({ offer: { status: 'pending' } });
    });

    it('words an expired ask on an offer as an ask', async () => {
        const service = new CoordinationService(pool);
        await pool.query("UPDATE request_workflows SET post_type = 'offer' WHERE post_uri = $1", [secondRequestUri]);
        await service.createOffer(helperDid, { requestUri: secondRequestUri, note: null }, pickupTime);
        await service.runExpirySweep(new Date(pickupTime.getTime() + 8 * 24 * 60 * 60 * 1000));
        expect(await service.listInbox(helperDid)).toMatchObject({ items: expect.arrayContaining([
            expect.objectContaining({ title: 'Ask expired', summary: 'An ask expired without being accepted.' }),
        ]) });
    });

    it('uses the county representative point for advisory matching and labels its distance origin', async () => {
        const area=lookupCountyArea('17031')!;
        await pool.query('UPDATE indexer_aid_post_projections SET county_id=$2,postal_code=NULL,latitude=$3,longitude=$4 WHERE uri=$1',[requestUri,area.countyId,area.latitude,area.longitude]);
        await pool.query(`UPDATE volunteer_private_profiles SET matching_preferences=jsonb_set(matching_preferences,'{maxDistanceKm}','10000') WHERE did=$1`,[helperDid]);
        const result=await new CoordinationService(pool).matchRequest(requesterDid,{requestUri,requiredLanguages:[],accessibilityNeeds:[]},pickupTime);
        expect(result).toMatchObject({candidates:expect.arrayContaining([expect.objectContaining({kind:'volunteer',explanations:expect.arrayContaining([expect.stringContaining('from the county area')])})])});
    });

    it('migrates existing one-helper workflows and arrangements without changing their data', async () => {
        const client=await pool.connect();
        try {
            await client.query('BEGIN');
            await client.query('CREATE SCHEMA pickup_migration_fixture');
            await client.query('SET LOCAL search_path TO pickup_migration_fixture, pg_catalog');
            await client.query(`CREATE TABLE request_workflows (post_uri text PRIMARY KEY, current_status text, assignment jsonb, handoff jsonb);
                CREATE TABLE coordination_connections (connection_id uuid PRIMARY KEY, request_uri text, helper_did text, status text);
                INSERT INTO request_workflows VALUES ('legacy','assigned','{"assigneeDid":"did:plc:legacy"}',NULL);
                INSERT INTO coordination_connections VALUES ('22222222-2222-4222-8222-222222222222','legacy','did:plc:legacy','active')`);
            await client.query(await readFile(new URL('./db/migrations/0038_bounded_pickup_capacity.sql',import.meta.url),'utf8'));
            expect((await client.query('SELECT * FROM request_workflows')).rows).toEqual([{post_uri:'legacy',current_status:'assigned',assignment:{assigneeDid:'did:plc:legacy'},handoff:null,helper_capacity:1,pickup_configured:false}]);
            expect((await client.query('SELECT status FROM coordination_connections')).rows).toEqual([{status:'active'}]);
        } finally { await client.query('ROLLBACK'); client.release(); }
    });

    it.each(['pickup', 'lifecycle'])('closes through %s with one history entry, audit and sync intent', async path => {
        const service = new CoordinationService(pool);
        const lifecycle = createLifecycleService(new PostgresLifecycleRepository(pool));
        const close = (did: string) => path === 'pickup'
            ? service.updatePickup(did, { action: 'close', requestUri }, pickupTime)
            : lifecycle.transitionFromBody({
                commandId: randomUUID(), postUri: requestUri, targetStatus: 'resolved', now: pickupTime.toISOString(),
            }, createAuthorizationContext(did, 'user'));
        await service.updatePickup(requesterDid, { action: 'set-capacity', requestUri, helperCapacity: 2 }, pickupTime);
        const connectionId = await accept(service, await offerFor(service, helperDid));
        const pending = await offerFor(service, await extraHelper('pending'));
        if (path === 'pickup') await expect(close(helperDid)).rejects.toMatchObject({ code: 'PICKUP_FORBIDDEN' });
        else expect(await close(helperDid)).toMatchObject({ statusCode: 403 });
        await expect(close(requesterDid)).rejects.toMatchObject({ code: 'PICKUP_HAS_ACTIVE_HELPERS' });
        const state = async () => (await pool.query(`
            SELECT current_status, public_sync_state, public_sync_attempt_id,
                (SELECT status FROM coordination_offers WHERE offer_id=$2) AS offer,
                (SELECT status FROM coordination_connections WHERE connection_id=$3) AS commitment,
                (SELECT count(*)::int FROM request_transition_events WHERE post_uri=$1 AND to_status='resolved') AS history,
                (SELECT count(*)::int FROM operational_audit_events WHERE subject_uri=$1 AND action='request.transitioned' AND command_id IN (SELECT 'audit:' || command_id FROM request_transition_events WHERE post_uri=$1)) AS audits
            FROM request_workflows WHERE post_uri=$1`, [requestUri, pending, connectionId])).rows[0];
        expect(await state()).toMatchObject({ current_status: 'assigned', offer: 'pending', commitment: 'active', history: 0, audits: 0 });
        await service.transitionConnection(helperDid, { connectionId, action: 'complete' }, pickupTime);
        await close(requesterDid);
        await expect(accept(service, pending)).rejects.toMatchObject({ code: 'OFFER_NOT_PENDING' });
        await expect(service.updatePickup(requesterDid, { action: 'set-capacity', requestUri, helperCapacity: 3 }, pickupTime))
            .rejects.toMatchObject({ code: 'REQUEST_NOT_AVAILABLE' });
        expect(await state()).toMatchObject({ current_status: 'resolved', public_sync_state: 'pending',
            public_sync_attempt_id: expect.any(String), offer: 'cancelled', commitment: 'completed', history: 1, audits: 1 });
    });

    it('rolls back pickup writes before receipt persistence and replays close on one connection', async () => {
        const single = new Pool({ connectionString: databaseUrl, max: 1, connectionTimeoutMillis: 1500 });
        const service = new CoordinationService(single);
        const executor = new PostgresIdempotencyExecutor(single);
        const capacityKey = randomUUID();
        const closeKey = randomUUID();
        const capacity = { requestUri, action: 'set-capacity', helperCapacity: 2 };
        const close = { requestUri, action: 'close' };
        const run = (body: unknown, idempotencyKey: string, fail = false) =>
            executor.execute({
                actorDid: requesterDid, method: 'POST', pathname: '/coordination/pickups',
                idempotencyKey, body,
            }, async client => {
                const result = await service.updatePickupInTransaction(client, requesterDid, body, pickupTime);
                if (fail) throw new Error('before receipt');
                return { statusCode: 200, body: result };
            });
        const snapshot = async () => (await single.query(`
            SELECT helper_capacity, pickup_configured, current_status,
                (SELECT status FROM coordination_offers WHERE request_uri = $1) AS offer,
                (SELECT count(*)::int FROM coordination_offer_events) AS events,
                (SELECT count(*)::int FROM activity_inbox_items) AS inbox,
                (SELECT count(*)::int FROM request_transition_events) AS transitions,
                (SELECT count(*)::int FROM operational_audit_events WHERE subject_uri = $1) AS audits,
                (SELECT count(*)::int FROM http_idempotency_commands WHERE actor_did = $2) AS commands
            FROM request_workflows WHERE post_uri = $1`, [requestUri, requesterDid])).rows[0];
        try {
            const initial = await snapshot();
            await expect(run(capacity, capacityKey, true)).rejects.toThrow('before receipt');
            expect(await snapshot()).toEqual(initial);
            await run(capacity, capacityKey);
            await service.createOffer(helperDid, { requestUri, note: null }, pickupTime);
            const pending = await snapshot();
            expect(pending).toMatchObject({ helper_capacity: 2, offer: 'pending' });
            await expect(run(close, closeKey, true)).rejects.toThrow('before receipt');
            expect(await snapshot()).toEqual(pending);

            const original = await run(close, closeKey);
            expect(await run(close, closeKey)).toEqual(original);
            await expect(run(capacity, closeKey)).rejects.toMatchObject({ code: 'IDEMPOTENCY_KEY_REUSED' });
            await single.query(`INSERT INTO account_deactivations
                (did_hash, command_id, result, requested_at, retention_until)
                VALUES ($1, 'pickup-deactivated', '{}', NOW(), NOW() + INTERVAL '1 year')`, [hash(requesterDid)]);
            await expect(run(close, closeKey)).rejects.toMatchObject({ code: 'ACCOUNT_DEACTIVATED' });
            expect(await snapshot()).toEqual({
                ...pending, current_status: 'resolved', offer: 'cancelled',
                events: pending.events + 1, inbox: pending.inbox + 1,
                transitions: pending.transitions + 1, audits: pending.audits + 1,
                commands: pending.commands + 1,
            });
        } finally {
            await single.end();
        }
    });

    it('preserves legacy defaults and validates requester-only bounded pickup capacity', async () => {
        const service = new CoordinationService(pool);
        expect((await pool.query('SELECT helper_capacity,pickup_configured FROM request_workflows WHERE post_uri=$1',[requestUri])).rows[0])
            .toEqual({helper_capacity:1,pickup_configured:false});
        for (const helperCapacity of [0,21,1.5]) await expect(service.updatePickup(requesterDid,{requestUri,action:'set-capacity',helperCapacity},pickupTime))
            .rejects.toMatchObject({code:'INVALID_PICKUP'});
        await expect(service.updatePickup(helperDid,{requestUri,action:'set-capacity',helperCapacity:2},pickupTime)).rejects.toMatchObject({code:'PICKUP_FORBIDDEN'});
        await service.updatePickup(requesterDid,{requestUri,action:'set-capacity',helperCapacity:2},pickupTime);
        expect((await new CoordinationService(pool).listMine(requesterDid,pickupTime)).pickups).toEqual(expect.arrayContaining([
            expect.objectContaining({requestUri,helperCapacity:2,configured:true,occupied:0})]));
    });

    it('rolls back each coordination command on receipt failure and replays on one connection', async () => {
        const single = new Pool({ connectionString: databaseUrl, max: 1, connectionTimeoutMillis: 1500 });
        const service = new CoordinationService(single);
        const executor = new PostgresIdempotencyExecutor(single);
        const snapshot = async () => (await single.query(`
            SELECT current_status,
                (SELECT status FROM coordination_offers) AS offer,
                (SELECT status FROM coordination_connections) AS connection,
                (SELECT count(*) FROM coordination_offer_events) AS events,
                (SELECT count(*) FROM activity_inbox_items) AS inbox,
                (SELECT count(*) FROM http_idempotency_commands) AS receipts
            FROM request_workflows WHERE post_uri = $1`, [requestUri])).rows[0];
        const check = async (
            path: string, actorDid: string, body: unknown,
            method: 'createOfferInTransaction' | 'decideOfferInTransaction' | 'transitionConnectionInTransaction',
        ) => {
            const command = { actorDid, method: 'POST', pathname: '/coordination/' + path, idempotencyKey: randomUUID(), body };
            let calls = 0;
            const run = () => executor.execute(command, async client => {
                const output = await service[method](client, actorDid, body, pickupTime);
                if (++calls === 1) {
                    // The failed UPDATE also rolls back this transaction-local constraint.
                    await client.query(`ALTER TABLE http_idempotency_commands
                        ADD CONSTRAINT interrupt_receipt CHECK (completed_at IS NULL) NOT VALID`);
                }
                return { statusCode: path === 'offers' ? 201 : 200, body: output };
            });
            const before = await snapshot();
            await expect(run()).rejects.toMatchObject({ constraint: 'interrupt_receipt' });
            expect(await snapshot()).toEqual(before);
            const result = await run();
            const committed = await snapshot();
            expect(await run()).toEqual(result);
            expect(calls).toBe(2);
            expect(await snapshot()).toEqual(committed);
            return result.body;
        };
        try {
            const created = await check('offers', helperDid, { requestUri, note: null }, 'createOfferInTransaction') as { offer: { id: string } };
            const accepted = await check('offer-decisions', requesterDid,
                { offerId: created.offer.id, decision: 'accept' }, 'decideOfferInTransaction') as { connection: { id: string } };
            await check('connections', helperDid, { connectionId: accepted.connection.id, action: 'cancel' }, 'transitionConnectionInTransaction');
            expect(await snapshot()).toMatchObject({ connection: 'cancelled' });
        } finally {
            await single.end();
        }
    });

    it('serializes a capacity reduction against acceptance without losing commitments', async () => {
        const service = new CoordinationService(pool);
        const resize = (helperCapacity: number) =>
            service.updatePickup(requesterDid, { action: 'set-capacity', requestUri, helperCapacity }, pickupTime);
        await resize(2);
        const first = await offerFor(service, helperDid);
        const connectionId = await accept(service, first);
        const second = await offerFor(service, await extraHelper('racing'));
        const outcomes = await Promise.allSettled([resize(1), accept(service, second)]);
        expect(outcomes.filter(result => result.status === 'fulfilled')).toHaveLength(1);
        const reduced = outcomes[0].status === 'fulfilled';
        expect(outcomes[reduced ? 1 : 0]).toMatchObject({ status: 'rejected',
            reason: { code: reduced ? 'PICKUP_FULL' : 'CAPACITY_BELOW_COMMITMENTS' } });
        expect(await accept(service, first)).toBe(connectionId);
        const places = reduced ? 1 : 2;
        expect((await pool.query(`
            SELECT helper_capacity, (SELECT count(*)::int FROM coordination_connections
                WHERE request_uri=$1 AND status IN ('active','completed')) AS occupied,
                (SELECT status FROM coordination_offers WHERE offer_id=$2) AS offer
            FROM request_workflows WHERE post_uri=$1`, [requestUri, second])).rows[0])
            .toEqual({ helper_capacity: places, occupied: places, offer: reduced ? 'pending' : 'accepted' });
    });

    it('serializes final-place acceptance, replays without duplicates and releases a cancelled place once', async () => {
        const service = new CoordinationService(pool);
        const second = await extraHelper('second'); const third = await extraHelper('third');
        await service.updatePickup(requesterDid,{requestUri,action:'set-capacity',helperCapacity:2},pickupTime);
        const ids = await Promise.all([helperDid,second,third].map(did=>offerFor(service,did)));
        const firstConnection = await accept(service,ids[0]!);
        const executor = new PostgresIdempotencyExecutor(pool);
        const race = await Promise.allSettled(ids.slice(1).map(offerId => {
            const body = { offerId, decision: 'accept' };
            return executor.execute({
                actorDid: requesterDid, method: 'POST', pathname: '/coordination/offer-decisions',
                idempotencyKey: randomUUID(), body,
            }, async client => ({
                statusCode: 200,
                body: await service.decideOfferInTransaction(client, requesterDid, body, pickupTime),
            }));
        }));
        expect((await pool.query('SELECT count(*)::int AS count FROM activity_inbox_items')).rows[0].count).toBe(5);
        expect((await pool.query('SELECT count(*)::int AS count FROM coordination_connections')).rows[0].count).toBe(2);
        expect(race.filter(result=>result.status==='fulfilled')).toHaveLength(1);
        expect(race.find(result=>result.status==='rejected')).toMatchObject({reason:{code:'PICKUP_FULL'}});
        expect(await accept(service,ids[0]!)).toBe(firstConnection);
        const waiting = race[0]!.status === 'rejected' ? ids[1]! : ids[2]!;
        expect((await pool.query("SELECT status FROM coordination_offers WHERE offer_id=$1",[waiting])).rows[0].status).toBe('pending');
        await expect(service.updatePickup(requesterDid,{requestUri,action:'set-capacity',helperCapacity:1},pickupTime)).rejects.toMatchObject({code:'CAPACITY_BELOW_COMMITMENTS'});
        await Promise.all([1,2].map(()=>service.transitionConnection(helperDid,{connectionId:firstConnection,action:'cancel'},pickupTime)));
        await accept(service,waiting);
        expect((await pool.query("SELECT count(*)::int AS count FROM coordination_connections WHERE request_uri=$1 AND status='active'",[requestUri])).rows[0].count).toBe(2);
        // A new pending offer from an already committed helper must not duplicate its place.
        const committed = (await pool.query("SELECT helper_did FROM coordination_connections WHERE request_uri=$1 AND status='active' LIMIT 1",[requestUri])).rows[0].helper_did;
        const duplicate = await offerFor(service,committed);
        await expect(accept(service,duplicate)).rejects.toMatchObject({code:'HELPER_ALREADY_COMMITTED'});
    });

    it('keeps per-helper completion, schedules and private feedback separate until the requester closes', async () => {
        const service = new CoordinationService(pool); const second = await extraHelper('private');
        await service.updatePickup(requesterDid,{requestUri,action:'set-capacity',helperCapacity:2},pickupTime);
        const firstId=await offerFor(service,helperDid); const secondId=await offerFor(service,second);
        const first=await accept(service,firstId); const other=await accept(service,secondId);
        await service.transitionConnection(helperDid,{connectionId:first,action:'complete'},pickupTime);
        await service.submitFeedback(helperDid,{connectionId:first,outcome:'successful',rating:5,comment:'Only my private outcome',tags:[]},pickupTime);
        expect((await pool.query('SELECT current_status,handoff FROM request_workflows WHERE post_uri=$1',[requestUri])).rows[0]).toMatchObject({current_status:'assigned',handoff:null});
        expect((await pool.query('SELECT status FROM coordination_connections WHERE connection_id=$1',[other])).rows[0].status).toBe('active');
        await expect(service.updatePickup(requesterDid,{requestUri,action:'close'},pickupTime)).rejects.toMatchObject({code:'PICKUP_HAS_ACTIVE_HELPERS'});
        await expect(service.transitionConnection(second,{connectionId:first,action:'complete'},pickupTime)).rejects.toMatchObject({code:'CONNECTION_FORBIDDEN'});
        const privateView=JSON.stringify(await service.listMine(second,pickupTime));
        expect(privateView).not.toContain(helperDid); expect(privateView).not.toContain(first);
        expect(JSON.stringify(await service.listFeedback(second))).not.toContain('Only my private outcome');
        const {CoordinationSchedulingService}=await import('./coordination-scheduling-service.js');
        const scheduling=new CoordinationSchedulingService(pool);
        await scheduling.propose(second,{connectionId:other,startAt:'2026-02-02T12:00:00Z',endAt:'2026-02-02T13:00:00Z',timezone:'UTC'},pickupTime);
        expect((await scheduling.list(helperDid)).windows).toHaveLength(0);
        await service.transitionConnection(second,{connectionId:other,action:'complete'},pickupTime);
        await service.updatePickup(requesterDid,{requestUri,action:'close'},pickupTime);
        expect((await pool.query('SELECT current_status FROM request_workflows WHERE post_uri=$1',[requestUri])).rows[0].current_status).toBe('resolved');
        expect((await pool.query('SELECT helper_capacity,pickup_configured FROM request_workflows WHERE post_uri=$1',[requestUri])).rows[0]).toEqual({helper_capacity:2,pickup_configured:true});
    });

    it.each([
        ['helper', helperDid, requesterDid], ['requester', requesterDid, helperDid],
    ])('takes a safety flag after a block, but not once closing the %s account removed the connection', async (_, leaver, stayer) => {
        const service = new CoordinationService(pool);
        const connectionId = await accept(service, await offerFor(service, helperDid));
        await service.transitionConnection(helperDid, { connectionId, action: 'complete' }, pickupTime);
        const flag = (actorDid: string) => service.submitFeedback(actorDid,
            { connectionId, outcome: 'unsuccessful', rating: 1, comment: null, tags: ['safety-concern'] }, pickupTime);
        const cases = async () => (await pool.query(`SELECT 1 FROM moderation_queue_items q
            JOIN moderation_notification_events n USING (subject_uri)`)).rowCount;
        await pool.query(`INSERT INTO user_blocks (command_id, blocker_did, subject_did, retention_until, created_at)
            VALUES ('flag-block', $1, $2, NOW() + INTERVAL '30 days', NOW())`, [requesterDid, helperDid]);
        // Blocked by the other person, then blocked by their own choice.
        await expect(flag(helperDid)).resolves.toMatchObject({ safetyEscalated: true });
        await expect(flag(requesterDid)).resolves.toMatchObject({ safetyEscalated: true });
        expect(await cases()).toBe(2);

        await pool.query('DELETE FROM coordination_outcome_feedback');
        await new AccountPrivacyService(pool).deactivate(leaver, 'flag-deactivation', pickupTime);
        // Closing an account removes its connections, so the person left behind has nothing to flag.
        await expect(flag(stayer)).rejects.toMatchObject({ statusCode: 404, code: 'CONNECTION_NOT_FOUND' });
        await expect(flag(leaver)).rejects.toMatchObject({ statusCode: 404, code: 'CONNECTION_NOT_FOUND' });
        expect(await cases()).toBe(2);
    });

    it('retains scheduling conflicts, account safety and database admission guards for pickups', async () => {
        const service=new CoordinationService(pool); const second=await extraHelper('scheduling');
        await service.updatePickup(requesterDid,{requestUri,action:'set-capacity',helperCapacity:2},pickupTime);
        const first=await accept(service,await offerFor(service,helperDid));
        const otherOffer=await offerFor(service,second);
        await pool.query(`INSERT INTO user_blocks (command_id,blocker_did,subject_did,retention_until,created_at)
            VALUES ('pickup-block',$1,$2,NOW()+INTERVAL '30 days',NOW())`,[requesterDid,second]);
        await expect(accept(service,otherOffer)).rejects.toMatchObject({code:'PARTICIPANTS_BLOCKED'});
        await pool.query('DELETE FROM user_blocks');
        const other=await accept(service,otherOffer);
        const {CoordinationSchedulingService}=await import('./coordination-scheduling-service.js');
        const scheduling=new CoordinationSchedulingService(pool);
        const interval={startAt:'2026-02-02T12:00:00Z',endAt:'2026-02-02T13:00:00Z',timezone:'UTC'};
        await scheduling.propose(helperDid,{connectionId:first,...interval},pickupTime);
        await scheduling.propose(second,{connectionId:other,...interval},pickupTime);
        await scheduling.decide(requesterDid,{connectionId:first,action:'accept',expectedVersion:1},pickupTime);
        await expect(scheduling.decide(requesterDid,{connectionId:other,action:'accept',expectedVersion:1},pickupTime)).rejects.toMatchObject({code:'SCHEDULE_CONFLICT'});
        await expect(pool.query(`INSERT INTO coordination_connections SELECT (jsonb_populate_record(NULL::coordination_connections,
            to_jsonb(c)||jsonb_build_object('connection_id','33333333-3333-4333-8333-333333333333','offer_id',$2::text))).*
            FROM coordination_connections c WHERE connection_id=$1`,[first,otherOffer])).rejects.toMatchObject({code:expect.stringMatching(/23514|23505/)});
        const exported=await new AccountPrivacyService(pool).exportFor(requesterDid);
        expect(exported).toMatchObject({data:{workflows:expect.arrayContaining([expect.objectContaining({postUri:requestUri,helperCapacity:2,pickupConfigured:true})])}});
    });

    it('expires only one helper place without reopening or completing another helper arrangement', async () => {
        const service=new CoordinationService(pool); const second=await extraHelper('expiry');
        await service.updatePickup(requesterDid,{requestUri,action:'set-capacity',helperCapacity:2},pickupTime);
        const first=await accept(service,await offerFor(service,helperDid));
        const other=await accept(service,await offerFor(service,second));
        await pool.query("UPDATE coordination_connections SET accepted_at=$2::timestamptz - INTERVAL '31 days' WHERE connection_id=$1",[first,pickupTime]);
        await service.runExpirySweep(pickupTime);
        expect((await pool.query('SELECT status FROM coordination_connections WHERE connection_id=$1',[first])).rows[0].status).toBe('expired');
        expect((await pool.query('SELECT status FROM coordination_connections WHERE connection_id=$1',[other])).rows[0].status).toBe('active');
        expect((await pool.query('SELECT current_status FROM request_workflows WHERE post_uri=$1',[requestUri])).rows[0].current_status).toBe('assigned');
        const replacement=await offerFor(service,helperDid); await accept(service,replacement);
    });

    it('keeps identities private until acceptance and persists offer, connection, handoff, inbox, and outcome state', async () => {
        const offeredAt = new Date('2026-01-02T12:00:00.000Z');
        const service = new CoordinationService(pool);
        const created = await service.createOffer(
            helperDid,
            { requestUri, note: 'I can deliver on Thursday.' },
            offeredAt,
        );
        const offerId = (created as { offer: { id: string } }).offer.id;
        expect(JSON.stringify(created)).not.toContain(helperDid);

        const restarted = new CoordinationService(pool);
        const requesterPending = await restarted.listMine(
            requesterDid,
            offeredAt,
        );
        expect(requesterPending).toMatchObject({
            offers: [
                expect.objectContaining({
                    id: offerId,
                    direction: 'received',
                    status: 'pending',
                }),
            ],
        });
        expect(JSON.stringify(requesterPending)).not.toContain(helperDid);

        const accepted = await restarted.decideOffer(
            requesterDid,
            { offerId, decision: 'accept' },
            new Date('2026-01-03T12:00:00.000Z'),
        );
        expect(accepted).toMatchObject({
            offer: {
                status: 'accepted',
                requesterDid,
                helperDid,
            },
            connection: {
                status: 'active',
                counterpartDid: helperDid,
            },
        });
        const connectionId = (
            accepted as { connection: { id: string } }
        ).connection.id;

        await restarted.transitionConnection(
            helperDid,
            { connectionId, action: 'complete' },
            new Date('2026-01-04T12:00:00.000Z'),
        );
        await expect(
            restarted.submitFeedback(
                requesterDid,
                {
                    connectionId,
                    outcome: 'successful',
                    rating: 5,
                    comment: 'Groceries arrived safely.',
                    tags: ['timely', 'respectful'],
                },
                new Date('2026-01-05T12:00:00.000Z'),
            ),
        ).resolves.toMatchObject({
            feedback: { outcome: 'successful', rating: 5 },
        });
        await expect(
            restarted.submitFeedback(requesterDid, {
                connectionId,
                outcome: 'successful',
                rating: 5,
                comment: null,
                tags: [],
            }),
        ).rejects.toMatchObject({
            statusCode: 409,
            code: 'OUTCOME_FEEDBACK_ALREADY_SUBMITTED',
        });

        const workflow = await pool.query<{
            current_status: string;
            assignment: { offerId: string };
            handoff: { connectionId: string };
        }>(
            `SELECT current_status, assignment, handoff
             FROM request_workflows WHERE post_uri = $1`,
            [requestUri],
        );
        expect(workflow.rows[0]).toMatchObject({
            current_status: 'resolved',
            assignment: { offerId },
            handoff: { connectionId },
        });
        const inbox = await restarted.listInbox(requesterDid);
        expect(inbox).toMatchObject({
            items: expect.arrayContaining([
                expect.objectContaining({ type: 'offer' }),
                expect.objectContaining({ type: 'outcome' }),
            ]),
        });
        expect(JSON.stringify(inbox)).not.toContain('message_received');
        expect(JSON.stringify(inbox)).not.toContain('conversation');
        await expect(restarted.listInbox(helperDid)).resolves.toMatchObject({
            items: expect.arrayContaining([
                expect.objectContaining({ type: 'verification' }),
            ]),
        });

        const privacy = new AccountPrivacyService(pool);
        await expect(privacy.exportFor(requesterDid)).resolves.toMatchObject({
            data: {
                coordination: {
                    offers: [
                        expect.objectContaining({
                            id: offerId,
                            status: 'accepted',
                            helperDid,
                        }),
                    ],
                    connections: [
                        expect.objectContaining({
                            id: connectionId,
                            status: 'completed',
                        }),
                    ],
                    feedback: [
                        expect.objectContaining({
                            connectionId,
                            outcome: 'successful',
                        }),
                    ],
                },
            },
        });
        await expect(
            privacy.deactivate(
                helperDid,
                'coordination-helper-deactivation',
                new Date('2026-01-06T12:00:00.000Z'),
            ),
        ).resolves.toMatchObject({
            status: 'deactivated',
            removed: {
                coordinationOffers: 1,
                publicVolunteerProfiles: 1,
                privateVolunteerProfile: 1,
            },
        });
        const remaining = await pool.query(
            `SELECT 1 FROM coordination_connections
             WHERE helper_did = $1`,
            [helperDid],
        );
        expect(remaining.rowCount).toBe(0);
    });

    it('atomically escalates safety-concern outcomes without copying private comments or identity', async () => {
        const service = new CoordinationService(pool);
        const created = await service.createOffer(
            helperDid,
            { requestUri, note: null },
            new Date('2026-02-01T12:00:00.000Z'),
        );
        const offerId = (created as { offer: { id: string } }).offer.id;
        const accepted = await service.decideOffer(
            requesterDid,
            { offerId, decision: 'accept' },
            new Date('2026-02-02T12:00:00.000Z'),
        );
        const connectionId = (
            accepted as { connection: { id: string } }
        ).connection.id;
        await service.transitionConnection(
            requesterDid,
            { connectionId, action: 'complete' },
            new Date('2026-02-03T12:00:00.000Z'),
        );

        const privateComment = 'Private safety narrative for the feedback owner.';
        await expect(
            service.submitFeedback(
                helperDid,
                {
                    connectionId,
                    outcome: 'unsuccessful',
                    rating: 1,
                    comment: privateComment,
                    tags: ['safety-concern'],
                },
                new Date('2026-02-04T12:00:00.000Z'),
            ),
        ).resolves.toMatchObject({
            safetyEscalated: true,
            feedback: {
                connectionId,
                tags: ['safety-concern'],
            },
        });

        const queue = await pool.query<{
            subject_uri: string;
            subject_type: string;
            priority: string;
            reason_codes: string[];
            safe_preview: Record<string, string>;
            context: Record<string, unknown>;
        }>(
            `SELECT subject_uri, subject_type, priority, reason_codes, queue_status, report_count, needs_triage,
                    safe_preview, context
             FROM moderation_queue_items
             WHERE latest_reason = 'Outcome feedback flagged for safety review'`,
        );
        expect(queue.rows).toHaveLength(1);
        expect(queue.rows[0]).toMatchObject({
            queue_status: 'queued', report_count: 1, needs_triage: false,
            subject_type: 'other',
            priority: 'high',
            reason_codes: ['outcome-safety-concern'],
            safe_preview: {
                source: 'outcome-feedback',
                outcome: 'unsuccessful',
                rating: '1',
                requestReference: hash(requestUri),
                connectionReference: connectionId,
            },
        });
        const queueJson = JSON.stringify(queue.rows[0]);
        expect(queueJson).not.toContain(privateComment);
        expect(queueJson).not.toContain(requesterDid);
        expect(queueJson).not.toContain(helperDid);

        const notifications = await pool.query<{
            priority: string;
            reason_codes: string[];
        }>(
            `SELECT priority, reason_codes
             FROM moderation_notification_events
             WHERE subject_uri = $1`,
            [queue.rows[0]!.subject_uri],
        );
        expect(notifications.rows).toEqual([
            {
                priority: 'high',
                reason_codes: ['outcome-safety-concern'],
            },
        ]);

        await expect(
            service.submitFeedback(helperDid, {
                connectionId,
                outcome: 'unsuccessful',
                rating: 1,
                comment: null,
                tags: ['safety-concern'],
            }),
        ).rejects.toMatchObject({
            statusCode: 409,
            code: 'OUTCOME_FEEDBACK_ALREADY_SUBMITTED',
        });
        await expect(
            pool.query(`SELECT COUNT(*)::int AS count FROM moderation_queue_items`),
        ).resolves.toMatchObject({ rows: [{ count: 1 }] });
        await expect(
            pool.query(
                `SELECT COUNT(*)::int AS count FROM moderation_notification_events`,
            ),
        ).resolves.toMatchObject({ rows: [{ count: 1 }] });
    });

    it('rechecks block and request state, expires offers, and returns deterministic explainable matches without reputation', async () => {
        const service = new CoordinationService(pool);
        const first = await service.matchRequest(
            requesterDid,
            {
                requestUri,
                requiredLanguages: ['en'],
                accessibilityNeeds: ['wheelchair-accessible'],
            },
            new Date('2026-01-02T12:00:00.000Z'),
        );
        const second = await service.matchRequest(
            requesterDid,
            {
                requestUri,
                requiredLanguages: ['en'],
                accessibilityNeeds: ['wheelchair-accessible'],
            },
            new Date('2026-01-02T12:00:00.000Z'),
        );
        expect(first).toMatchObject({
            policy: {
                opaqueReputationScoreUsed: false,
                automaticAssignment: false,
            },
            candidates: [
                expect.objectContaining({
                    kind: 'volunteer',
                    verification: 'active',
                    assignment: 'manual-only',
                    explanations: expect.arrayContaining([
                        'Matches requested languages: en.',
                    ]),
                }),
            ],
        });
        expect(
            (first as { candidates: Array<{ candidateRef: string }> })
                .candidates[0]?.candidateRef,
        ).toBe(
            (second as { candidates: Array<{ candidateRef: string }> })
                .candidates[0]?.candidateRef,
        );
        expect(JSON.stringify(first)).not.toContain(helperDid);
        expect(
            (first as { candidates: Array<Record<string, unknown>> })
                .candidates[0],
        ).not.toHaveProperty('reputationScore');

        const offer = await service.createOffer(
            helperDid,
            { requestUri: secondRequestUri, note: null },
            new Date('2026-01-02T12:00:00.000Z'),
        );
        const offerId = (offer as { offer: { id: string } }).offer.id;
        await pool.query(
            `INSERT INTO user_blocks (
                command_id, blocker_did, subject_did, reason,
                retention_until, created_at
             ) VALUES (
                'coordination-block', $1, $2, NULL,
                NOW() + INTERVAL '30 days', NOW()
             )`,
            [requesterDid, helperDid],
        );
        await expect(
            service.decideOffer(
                requesterDid,
                {
                    offerId,
                    decision: 'accept',
                },
                new Date('2026-01-03T12:00:00.000Z'),
            ),
        ).rejects.toMatchObject({
            statusCode: 409,
            code: 'PARTICIPANTS_BLOCKED',
        });
        await pool.query(`DELETE FROM user_blocks`);
        const expiry = await service.runExpirySweep(
            new Date('2026-01-10T12:00:00.000Z'),
        );
        expect(expiry.offersExpired).toBe(1);
        await expect(service.listMine(helperDid)).resolves.toMatchObject({
            offers: [expect.objectContaining({ status: 'expired' })],
        });
    });
});
