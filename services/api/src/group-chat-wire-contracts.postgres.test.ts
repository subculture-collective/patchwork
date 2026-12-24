import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { readFileSync } from 'node:fs';
import { createServer, type Server } from 'node:http';
import { Pool } from 'pg';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { AccountPrivacyService } from './account-privacy-service.js';
import { DurableChatService } from './durable-chat-service.js';
import { DurableGroupService } from './durable-group-service.js';
import { authenticateRequest } from './http/authenticated-request.js';
import { createChatHandler } from './http/chat-handler.js';
import { createIdempotentMutation } from './http/idempotent-mutation.js';
import { PostgresIdempotencyExecutor } from './http/idempotency-store.js';

// The apps test their group conversations against these.
const fixture = (name: string) => JSON.parse(readFileSync(new URL(
    `../../../packages/mobile-contracts/fixtures/${name}.json`, import.meta.url), 'utf8'));
const did = (name: string) => `did:plc:${name}`;
const time = '2026-07-10T12:00:00.000Z';

/** The crew: bob owns it, erin moderates it, alice and carol are members. Alice asks to join the garden, which frank owns and grace moderates. */
describe('native group chat HTTP contracts', () => {
    const pool = new Pool({ connectionString: process.env.TEST_DATABASE_URL, max: 5 });
    const groups = new DurableGroupService(pool);
    const handler = createChatHandler({ service: new DurableChatService(pool),
        // Each token names the fictional account it signs in.
        authenticate: incoming => authenticateRequest(incoming, {
            resolveSession: async token => ({ did: did(token) }), resolveRole: async () => 'user' }),
        executeIdempotent: createIdempotentMutation(new PostgresIdempotencyExecutor(pool)) });
    let server: Server;
    let origin: string;
    let crew: string;
    let garden: string;
    let room: string;
    let roomChat: string;
    let request: string;
    let requestChat: string;

    const call = async (actor: string, path: string, body?: Record<string, unknown>) => {
        const response = await fetch(origin + path, { method: body ? 'POST' : 'GET', headers: { authorization: `Bearer ${actor}`,
            'content-type': 'application/json', 'idempotency-key': randomUUID() }, ...(body ? { body: JSON.stringify(body) } : {}) });
        return { status: response.status, body: await response.json() as Record<string, any> };
    };
    const read = (actor: string, conversationId: string) => call(actor, `/chat/messages?conversationId=${conversationId}`);
    const listed = async (actor: string) => ((await call(actor, '/chat/conversations')).body.conversations as { id: string }[]).map(row => row.id);
    const send = async (actor: string, conversationId: string, body: string) => {
        const sent = await call(actor, '/chat/messages', { conversationId, clientMessageId: randomUUID(), body });
        expect(sent.status).toBe(201);
        return sent.body.message.id as string;
    };
    const makeGroup = async (owner: string, name: string, visibility: string, people: Record<string, string>) => {
        const { group } = await groups.create(did(owner), { name, purpose: 'Share surplus food.', description: '', visibility }) as
            { group: { id: string; rooms: { id: string }[] } };
        for (const [person, role] of Object.entries(people)) {
            const { invitation } = await groups.invite(did(owner), { groupId: group.id, inviteeDid: did(person), role }) as
                { invitation: { token: string } };
            await groups.respondToInvitation(did(person), { token: invitation.token, action: 'accept' });
        }
        return { id: group.id, room: group.rooms[0]!.id };
    };
    const block = (one: string, two: string) => pool.query(`INSERT INTO user_blocks (command_id,blocker_did,subject_did,created_at)
        VALUES ('group-chat-block',$1,$2,NOW())`, [did(one), did(two)]);
    const review = (subject: string) => pool.query(`INSERT INTO moderation_queue_items(subject_uri,queue_id,subject_type,latest_reason,updated_at)
        VALUES ($1,$1,'other','group-chat',NOW())`, [subject]);
    const close = (person: string) => new AccountPrivacyService(pool).deactivate(did(person), randomUUID());

    /** Fixed times, and the IDs of the group fixtures, so a response can be compared with one. */
    const matches = (name: string, body: unknown, messages: string[] = []) => {
        const ids = new Map([[crew, '2'], [room, '5'], [roomChat, 'b'], [request, '7'], [garden, '3'], [requestChat, '8']]
            .map(([id, digit]) => [id, '00000000-0000-4000-8000-000000000000'.replace(/0/g, digit!).replace(/-4(.{3})-8/, '-4$1-8')]));
        messages.forEach((id, index) => ids.set(id, `message-${index + 1}`));
        expect(JSON.parse(JSON.stringify(body), (key, value) => typeof value !== 'string' ? value
            : /At$/.test(key) ? time : ids.get(value) ?? value), name).toEqual(fixture(name));
    };

    beforeAll(async () => {
        server = createServer((incoming, response) => {
            if (!handler(incoming, response, new URL(incoming.url ?? '/', origin))) response.writeHead(404).end();
        });
        server.listen(0, '127.0.0.1');
        await once(server, 'listening');
        const address = server.address();
        if (!address || typeof address === 'string') throw new Error('No test port');
        origin = `http://127.0.0.1:${address.port}`;
    });
    afterAll(async () => {
        server.close();
        await pool.end();
    });
    beforeEach(async () => {
        await pool.query(`TRUNCATE http_idempotency_commands,groups,chat_conversations,chat_messages,user_blocks,account_deactivations,
            moderation_queue_items,notification_intents,activity_inbox_items,request_workflows RESTART IDENTITY CASCADE`);
        ({ id: crew, room } = await makeGroup('bob', 'Fictional pantry crew', 'private',
            { erin: 'moderator', carol: 'member', alice: 'member' }));
        ({ id: garden } = await makeGroup('frank', 'Fictional garden', 'public', { grace: 'moderator', heidi: 'member' }));
        const application = await groups.requestToJoin(did('alice'), { groupId: garden, introduction: 'I can help on Saturdays.' });
        ({ id: request, conversationId: requestChat } = application.request as { id: string; conversationId: string });
        const opened = await call('alice', '/chat/conversations', { kind: 'group', roomId: room });
        expect(opened.status).toBe(201);
        roomChat = opened.body.conversation.id;
        matches('chat-room-opened', opened.body);
    });

    it('names a room and a join request, and keeps what people who left had written', async () => {
        const messages = [await send('erin', roomChat, 'Goodbye, everyone.'),
            await send('carol', roomChat, 'The fictional key is in the box.')];
        expect((await call('alice', '/chat/read', { conversationId: roomChat, throughMessageId: messages[1] })).status).toBe(200);
        await close('erin');
        await groups.leave(did('carol'), { groupId: crew });
        messages.push(await send('alice', roomChat, 'I can open the pantry at nine.'));
        await call('bob', '/chat/read', { conversationId: roomChat, throughMessageId: messages[2] });
        messages.push(await send('bob', roomChat, 'Thank you both.'));
        const list = await call('alice', '/chat/conversations');
        matches('chat-group-conversations', list.body);
        matches('chat-room-messages', (await read('alice', roomChat)).body, messages);
        // The apps say that people who join later can read what was written before.
        const { invitation } = await groups.invite(did('bob'), { groupId: crew, inviteeDid: did('ivan'), role: 'member' }) as
            { invitation: { token: string } };
        await groups.respondToInvitation(did('ivan'), { token: invitation.token, action: 'accept' });
        expect((await read('ivan', roomChat)).body.messages).toHaveLength(4);
        await send('frank', requestChat, 'Can you come on Saturday?');
        // The inbox says which kind of conversation it is, and nothing of what was written.
        const items = await pool.query(`SELECT title,summary,action_url,metadata FROM activity_inbox_items
            WHERE recipient_did=$1 AND item_type='chat' ORDER BY metadata->>'kind' DESC,occurred_at DESC`, [did('alice')]);
        expect(items.rows.at(0)).toMatchObject({ action_url: `/chat?conversation=${requestChat}`, metadata: { kind: 'join-request' } });
        expect(items.rows.at(1)).toMatchObject({ action_url: `/chat?conversation=${roomChat}`, metadata: { kind: 'group' } });
        expect(JSON.stringify(items.rows)).not.toMatch(/Saturday|pantry|key|both/);
    });

    const roomEnds: Record<string, () => Promise<unknown>> = {
        removed: () => groups.removeMember(did('bob'), { groupId: crew, memberDid: did('alice') }),
        left: () => groups.leave(did('alice'), { groupId: crew }),
        roomClosed: () => groups.closeRoom(did('bob'), { groupId: crew, roomId: room }),
        groupClosed: () => groups.close(did('bob'), { groupId: crew }),
        blocked: () => block('carol', 'alice'),
        memberUnderReview: () => review(did('carol')),
        groupUnderReview: () => review(`patchwork:group:${crew}`),
    };
    it('names every way a room ends', () => expect(Object.keys(roomEnds)).toEqual(Object.keys(fixture('chat-group-refusals').room)));
    it.each(Object.keys(roomEnds))('refuses the room at once: %s', async name => {
        await send('bob', roomChat, 'Before the change.');
        expect((await read('alice', roomChat)).status).toBe(200);
        await roomEnds[name]!();
        const { status, body } = await read('alice', roomChat);
        expect({ status, code: body.error.code }).toEqual(fixture('chat-group-refusals').room[name]);
        expect(await listed('alice')).not.toContain(roomChat);
    });

    const decide = (action: string, actor = 'frank') => groups.decideJoinRequest(did(actor), { groupId: garden, requestId: request, action });
    // Who is refused, and what happened before.
    const requestEnds: Record<string, [string, () => Promise<unknown>]> = {
        ordinaryMember: ['heidi', async () => undefined],
        approved: ['alice', () => decide('approve')],
        declined: ['alice', () => decide('decline')],
        withdrawn: ['frank', () => decide('withdraw', 'alice')],
        expired: ['alice', () => pool.query(`UPDATE group_join_requests SET expires_at=NOW()-INTERVAL '1 second'`)],
        roleLost: ['grace', () => groups.changeRole(did('frank'), { groupId: garden, memberDid: did('grace'), role: 'member' })],
        moderatorRemoved: ['grace', () => groups.removeMember(did('frank'), { groupId: garden, memberDid: did('grace') })],
        groupClosed: ['alice', () => groups.close(did('frank'), { groupId: garden })],
        blocked: ['alice', () => block('grace', 'alice')],
        accountClosed: ['frank', () => close('alice')],
    };
    it('names every way a conversation about a request ends', () =>
        expect(Object.keys(requestEnds)).toEqual(Object.keys(fixture('chat-group-refusals').joinRequest)));
    it.each(Object.keys(requestEnds))('refuses the conversation about a request at once: %s', async name => {
        const [actor, change] = requestEnds[name]!;
        await send('frank', requestChat, 'Before the change.');
        if (name !== 'ordinaryMember') expect((await read(actor, requestChat)).status).toBe(200);
        await change();
        const { status, body } = await read(actor, requestChat);
        expect({ status, code: body.error.code }).toEqual(fixture('chat-group-refusals').joinRequest[name]);
        expect(await listed(actor)).not.toContain(requestChat);
    });
});
