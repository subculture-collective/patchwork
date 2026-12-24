import { readFileSync } from "node:fs";
import { createServer, type IncomingMessage } from "node:http";
import type { Pool } from "pg";
import {
  afterAll,
  beforeAll,
  beforeEach,
  describe,
  expect,
  it,
  vi,
} from "vitest";
import { DurableGroupService } from "../durable-group-service.js";
import { authenticateRequest } from "./authenticated-request.js";
import { createGroupHandler } from "./group-handler.js";
import { PostgresIdempotencyExecutor } from "./idempotency-store.js";
import { createIdempotentMutation } from "./idempotent-mutation.js";

// The group responses the native apps decode, from the real handler and service over SQL-page doubles.
const fixture = (name: string) =>
  JSON.parse(
    readFileSync(
      new URL(
        "../../../../packages/mobile-contracts/fixtures/" + name + ".json",
        import.meta.url,
      ),
      "utf8",
    ),
  );
const mine = fixture("group-mine");
const joins = fixture("group-join-requests");
const actor = "did:plc:alice";
const group = mine.groups[0];
const [application, others] = joins.requests;
const time = group.createdAt;

const groupRow = {
  group_id: group.id,
  owner_did: group.ownerDid,
  name: group.name,
  description: group.description,
  purpose: group.purpose,
  visibility: group.visibility,
  status: group.status,
  version: group.version,
  created_at: time,
  updated_at: time,
  closed_at: null,
  actor_role: group.actorRole,
};
const requestRow = (request: typeof application) => ({
  request_id: request.id,
  group_id: request.groupId,
  requester_did: request.requesterDid,
  introduction: request.introduction,
  status: request.status,
  expires_at: request.expiresAt,
  created_at: request.createdAt,
  updated_at: request.updatedAt,
  conversation_id: request.conversationId,
});

const owned = fixture("group-admin-mine");
let blocked = false;
let membership: Record<string, unknown> | undefined;
let listed = mine;
// The member a change is aimed at, and the application a decision is about.
let target: Record<string, unknown> | undefined;
let decided = requestRow(application);
const commands = new Map<
  string,
  { request_hash: string; status_code: number | null; response_body: unknown }
>();

const query = vi.fn(
  async (
    sql: string,
    params: unknown[] = [],
  ): Promise<{ rows: unknown[]; rowCount?: number }> => {
    if (sql.includes("INSERT INTO http_idempotency_commands")) {
      const key = params.slice(0, 4).join(" ");
      if (!commands.has(key))
        commands.set(key, {
          request_hash: String(params[4]),
          status_code: null,
          response_body: null,
        });
    } else if (sql.includes("FROM http_idempotency_commands")) {
      return { rows: [commands.get(params.join(" "))] };
    } else if (sql.includes("UPDATE http_idempotency_commands")) {
      Object.assign(commands.get(params.slice(0, 4).join(" "))!, {
        status_code: params[4],
        response_body: JSON.parse(String(params[5])),
      });
    } else if (
      sql.includes("FROM groups g JOIN group_memberships m USING (group_id)")
    ) {
      if (sql.includes("FOR UPDATE"))
        return { rows: membership ? [{ ...groupRow, ...membership }] : [] };
      const [shown] = listed.groups;
      return {
        rows: [
          {
            ...groupRow,
            owner_did: shown.ownerDid,
            actor_role: shown.actorRole,
          },
        ],
      };
    } else if (sql.includes("SELECT * FROM group_rooms")) {
      return {
        rows: group.rooms.map((room: Record<string, unknown>) => ({
          room_id: room.id,
          group_id: group.id,
          name: room.name,
          linked_request_uri: null,
          status: room.status,
          version: room.version,
          created_at: time,
          updated_at: time,
          closed_at: null,
        })),
      };
    } else if (sql.includes("FROM request_workflows w")) {
      return { rows: fixture("group-linkable-requests").requests };
    } else if (sql.includes("SELECT * FROM group_memberships")) {
      return { rows: target ? [target] : [] };
    } else if (sql.includes("SELECT group_id,member_did,role,status")) {
      if (sql.includes("FOR UPDATE")) return { rows: target ? [target] : [] };
      return {
        rows: listed.groups[0].members.map(
          (member: Record<string, unknown>) => ({
            group_id: group.id,
            member_did: member.did,
            role: member.role,
            status: member.status,
            joined_at: time,
            updated_at: time,
          }),
        ),
      };
    } else if (sql.includes("g.name AS group_name")) {
      const invitation = listed.invitations[0];
      if (!invitation) return { rows: [] };
      return {
        rows: [
          {
            invitation_id: invitation.id,
            group_id: invitation.groupId,
            group_name: invitation.groupName,
            invited_by_did: invitation.invitedByDid,
            requested_role: invitation.role,
            expires_at: invitation.expiresAt,
          },
        ],
      };
    } else if (
      sql.includes("FROM group_invitations") &&
      sql.includes("group_id=ANY")
    ) {
      return {
        rows: listed.outgoingInvitations.map(
          (invitation: Record<string, unknown>) => ({
            invitation_id: invitation.id,
            group_id: invitation.groupId,
            invitee_did: invitation.inviteeDid,
            invited_by_did: invitation.invitedByDid,
            requested_role: invitation.role,
            expires_at: invitation.expiresAt,
          }),
        ),
      };
    } else if (sql.includes("FROM group_invitations i JOIN groups g")) {
      return {
        rows: [
          {
            invitation_id: mine.invitations[0].id,
            group_id: group.id,
            invitee_did: actor,
            status: "pending",
            expires_at: "2020-01-01T00:00:00.000Z",
            group_status: "active",
          },
        ],
      };
    } else if (sql.includes("FROM group_join_requests r")) {
      return { rows: joins.requests.map(requestRow) };
    } else if (sql.includes("SELECT * FROM group_join_requests")) {
      return { rows: [decided] };
    } else if (sql.includes("UPDATE group_join_requests")) {
      return { rows: [{ ...requestRow(application), status: params[1] }] };
    } else if (
      sql.includes(
        "SELECT group_id,name,purpose,description,owner_did FROM groups",
      )
    ) {
      const named = [
        fixture("group-details").group,
        {
          ...fixture("group-details").group,
          id: others.groupId,
          name: others.groupName,
        },
      ].find((candidate) => candidate.id === params[0]);
      return {
        rows: named
          ? [
              {
                group_id: named.id,
                name: named.name,
                purpose: named.purpose,
                description: named.description,
                owner_did: "did:plc:bob",
              },
            ]
          : [],
      };
    } else if (sql.includes("SELECT member_did FROM group_memberships")) {
      // The signed-in member moderates the second group, so its applicant is listed for them too.
      return {
        rows:
          params[0] === others.groupId
            ? [{ member_did: actor }]
            : [{ member_did: "did:plc:bob" }],
      };
    } else if (sql.includes("COUNT(*)::text AS count")) {
      return { rows: [{ count: "4" }] };
    } else if (sql.includes("FROM user_blocks")) {
      return { rows: [], rowCount: blocked ? 1 : 0 };
    }
    return { rows: [], rowCount: 0 };
  },
);
const pool = {
  query,
  connect: async () => ({ query, release: () => {} }),
} as unknown as Pool;
const executor = new PostgresIdempotencyExecutor(pool);

describe("mobile group HTTP contracts", () => {
  const server = createServer();
  let origin: string;
  const handler = createGroupHandler({
    service: new DurableGroupService(pool),
    authenticate: (request: IncomingMessage) =>
      authenticateRequest(request, {
        resolveSession: async () => ({ did: actor }),
        resolveRole: async () => "user",
      }),
    executeIdempotent: createIdempotentMutation(executor),
  });
  const headers = { authorization: "Bearer member" };
  const get = async (path: string) => {
    const response = await fetch(origin + path, { headers });
    return [response.status, await response.json()] as const;
  };
  // The request ID differs for every response, so each fixture names itself instead.
  const post = async (
    path: string,
    body: unknown,
    key: string,
    error?: string,
  ) => {
    const response = await fetch(origin + path, {
      method: "POST",
      body: JSON.stringify(body),
      headers: {
        ...headers,
        "content-type": "application/json",
        "idempotency-key": key,
      },
    });
    const result = (await response.json()) as { error?: { requestId: string } };
    if (error && result.error) result.error.requestId = error;
    return [response.status, result] as const;
  };

  beforeAll(async () => {
    server.on("request", (request, response) => {
      if (!handler(request, response, new URL(request.url ?? "/", origin)))
        response.writeHead(404).end();
    });
    await new Promise<void>((resolve) =>
      server.listen(0, "127.0.0.1", resolve),
    );
    const address = server.address();
    if (!address || typeof address === "string")
      throw new Error("No test port");
    origin = "http://127.0.0.1:" + address.port;
  });
  beforeEach(() => {
    blocked = false;
    membership = undefined;
    listed = mine;
    target = undefined;
    decided = requestRow(application);
    commands.clear();
    query.mockClear();
  });
  afterAll(async () => {
    await new Promise<void>((resolve) => server.close(() => resolve()));
  });

  it("lists memberships, invitations and applications", async () => {
    expect(await get("/groups")).toEqual([200, mine]);
    // A moderator's list also holds other applicants. The apps must drop those themselves.
    expect(await get("/groups/join-requests")).toEqual([200, joins]);
  });

  it("lists the requests a member may link", async () => {
    expect(await get("/groups/linkable-requests")).toEqual([
      200,
      fixture("group-linkable-requests"),
    ]);
  });

  it("answers a hidden group and a blocked one in the same way", async () => {
    const details = fixture("group-details");
    expect(await get("/groups/details?groupId=" + details.group.id)).toEqual([
      200,
      details,
    ]);
    const unavailable = fixture("group-unavailable");
    const hidden = async (groupId: string) => {
      const [status, body] = await get("/groups/details?groupId=" + groupId);
      (body as typeof unavailable).error.requestId = "group-unavailable";
      expect([status, body]).toEqual([404, unavailable]);
    };
    // Private, closed and missing groups are all filtered out of the public query.
    await hidden("00000000-0000-4000-8000-000000000000");
    blocked = true;
    await hidden(details.group.id);
  });

  it("refuses an expired invitation", async () => {
    expect(
      await post(
        "/groups/invitation-responses",
        { token: "t".repeat(43), action: "accept" },
        "expired-1",
        "group-invitation-expired",
      ),
    ).toEqual([409, fixture("group-invitation-expired")]);
  });

  it("refuses a departure by an owner or by someone already removed", async () => {
    const leave = { groupId: group.id };
    membership = {
      member_did: actor,
      role: "owner",
      membership_status: "active",
    };
    expect(
      await post(
        "/groups/departures",
        leave,
        "leave-1",
        "group-owner-departure",
      ),
    ).toEqual([409, fixture("group-owner-departure")]);
    membership = {
      member_did: actor,
      role: "member",
      membership_status: "removed",
    };
    const [status, body] = await post(
      "/groups/departures",
      leave,
      "leave-2",
      "group-unavailable",
    );
    expect([status, body]).toEqual([404, fixture("group-unavailable")]);
  });

  it("applies a withdrawal sent twice with one key only once", async () => {
    const withdraw = {
      groupId: application.groupId,
      requestId: application.id,
      action: "withdraw",
    };
    for (let attempt = 0; attempt < 2; attempt++) {
      expect(
        await post("/groups/join-decisions", withdraw, "withdraw-1"),
      ).toEqual([200, fixture("group-join-withdrawn")]);
    }
    expect(
      query.mock.calls.filter(([sql]) =>
        sql.includes("UPDATE group_join_requests"),
      ),
    ).toHaveLength(1);
  });

  it("lists an owner's members and unanswered invitations", async () => {
    listed = owned;
    expect(await get("/groups")).toEqual([200, owned]);
  });

  const as = (role: string, status = "active") => ({
    member_did: actor,
    role,
    membership_status: status,
    ...(role === "owner" ? { owner_did: actor } : {}),
  });
  const person = (role: string) => ({
    group_id: group.id,
    member_did: "did:plc:carol",
    role,
    status: "active",
  });
  const invitee = { groupId: group.id, inviteeDid: "did:plc:frank" };
  const newGroup = {
    name: "Fictional seed swap",
    purpose: "Share seeds.",
    visibility: "private",
  };
  const newRoom = { groupId: group.id, name: "Fictional planning" };
  const oneRoom = { groupId: group.id, roomId: group.rooms[0].id };
  const hiddenRequest = "at://did:plc:erin/app.patchwork.aid.post/hidden";
  const member = { groupId: group.id, memberDid: "did:plc:carol" };

  it("answers a new invitation with its token once", async () => {
    membership = as("owner");
    const created = fixture("group-invitation-created");
    expect(
      await post("/groups/invitations", { ...invitee, role: "member" }, "i-1"),
    ).toEqual([
      201,
      {
        invitation: {
          ...created.invitation,
          id: expect.any(String),
          token: expect.stringMatching(/^[\w-]{43}$/),
          expiresAt: expect.any(String),
        },
      },
    ]);
  });

  const decision = {
    groupId: others.groupId,
    requestId: others.id,
    action: "approve",
  };
  const refusals = fixture("group-admin-refusals");
  const cases: Record<string, [string, unknown, () => void]> = {
    memberInvites: [
      "/groups/invitations",
      invitee,
      () => (membership = as("member")),
    ],
    moderatorInvitesModerator: [
      "/groups/invitations",
      { ...invitee, role: "moderator" },
      () => (membership = as("moderator")),
    ],
    blockedInvitee: [
      "/groups/invitations",
      invitee,
      () => {
        membership = as("owner");
        blocked = true;
      },
    ],
    memberRevokes: [
      "/groups/invitation-revocations",
      { groupId: group.id, invitationId: mine.invitations[0].id },
      () => (membership = as("member")),
    ],
    invitationGone: [
      "/groups/invitation-revocations",
      { groupId: group.id, invitationId: mine.invitations[0].id },
      () => (membership = as("moderator")),
    ],
    memberRemoves: [
      "/groups/member-removals",
      member,
      () => (membership = as("member")),
    ],
    moderatorRemovesModerator: [
      "/groups/member-removals",
      member,
      () => {
        membership = as("moderator");
        target = person("moderator");
      },
    ],
    moderatorRemovesOwner: [
      "/groups/member-removals",
      member,
      () => {
        membership = as("moderator");
        target = person("owner");
      },
    ],
    memberGone: [
      "/groups/member-removals",
      member,
      () => (membership = as("owner")),
    ],
    moderatorChangesRole: [
      "/groups/role-changes",
      { ...member, role: "moderator" },
      () => (membership = as("moderator")),
    ],
    ownerRoleChanged: [
      "/groups/role-changes",
      { ...member, role: "member" },
      () => {
        membership = as("owner");
        target = person("owner");
      },
    ],
    // A role the client claims is not part of any command.
    clientSuppliedRole: [
      "/groups/role-changes",
      { ...member, role: "moderator", actorRole: "owner" },
      () => (membership = as("member")),
    ],
    moderatorTransfers: [
      "/groups/ownership-transfers",
      member,
      () => (membership = as("moderator")),
    ],
    ownerLeaves: [
      "/groups/departures",
      { groupId: group.id },
      () => (membership = as("owner")),
    ],
    removedModerator: [
      "/groups/member-removals",
      member,
      () => (membership = as("moderator", "removed")),
    ],
    // The signed-in member does not moderate the group of their own application.
    memberDecides: [
      "/groups/join-decisions",
      {
        groupId: application.groupId,
        requestId: application.id,
        action: "approve",
      },
      () => {},
    ],
    blockedApplicant: [
      "/groups/join-decisions",
      decision,
      () => {
        decided = requestRow(others);
        blocked = true;
      },
    ],
    staleDecision: [
      "/groups/join-decisions",
      decision,
      () => (decided = requestRow({ ...others, status: "declined" })),
    ],
    memberCreatesRoom: [
      "/groups/rooms",
      newRoom,
      () => (membership = as("member")),
    ],
    memberClosesRoom: [
      "/groups/room-closures",
      oneRoom,
      () => (membership = as("member")),
    ],
    moderatorClosesGroup: [
      "/groups/closures",
      { groupId: group.id },
      () => (membership = as("moderator")),
    ],
    removedModeratorClosesRoom: [
      "/groups/room-closures",
      oneRoom,
      () => (membership = as("moderator", "removed")),
    ],
    roomInClosedGroup: [
      "/groups/rooms",
      newRoom,
      () => (membership = { ...as("owner"), status: "closed" }),
    ],
    closedGroupClosedAgain: [
      "/groups/closures",
      { groupId: group.id },
      () => (membership = { ...as("owner"), status: "closed" }),
    ],
    roomAlreadyClosed: [
      "/groups/room-closures",
      oneRoom,
      () => (membership = as("moderator")),
    ],
    invalidGroup: ["/groups", { ...newGroup, name: " " }, () => {}],
    invalidRoom: [
      "/groups/rooms",
      { ...newRoom, name: "r".repeat(81) },
      () => (membership = as("owner")),
    ],
    groupLinkedToHiddenRequest: [
      "/groups",
      { ...newGroup, linkedRequestUri: hiddenRequest },
      () => {},
    ],
    memberNotAuthorizedForRequest: [
      "/groups/rooms",
      { ...newRoom, linkedRequestUri: hiddenRequest },
      () => {
        membership = as("owner");
        target = person("member");
      },
    ],
  };

  it("covers every refusal the apps explain", () => {
    expect(Object.keys(cases).sort()).toEqual(Object.keys(refusals).sort());
  });

  it.each(Object.keys(cases))(
    "refuses %s and changes nothing",
    async (name) => {
      const [path, body, arrange] = cases[name]!;
      arrange();
      const [status, result] = await post(path, body, name);
      expect({
        status,
        code: (result as { error?: { code?: string } }).error?.code,
      }).toEqual(refusals[name]);
      // Every change to a group writes an audit row. A revocation that matches nothing writes none.
      expect(
        query.mock.calls.filter(([sql]) => sql.includes("group_audit_events")),
      ).toEqual([]);
    },
  );
});
