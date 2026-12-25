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
import {
  DirectoryResourceRecordClient,
  type AtDirectoryRecordTransport,
} from "@patchwork/at-client";
import { createPublicSubmissionSafetyGate } from "../public-submission-safety.js";
import { DirectoryResourceCommandService } from "../records/directory-resource-command-service.js";
import { authenticateRequest } from "./authenticated-request.js";
import { createProviderMutation } from "./idempotent-mutation.js";
import { PostgresIdempotencyExecutor } from "./idempotency-store.js";
import type { ModerationGateway } from "./moderation-gateway.js";

// The directory-listing requests the native apps send and the responses they decode, through the real
// handler, service, AT record client and idempotency store. Only the account server, the safety review
// and the database are doubles.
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
const listing = fixture("own-listing");
const published = fixture("own-listing-published");
const saved = fixture("own-listing-saved");
const requests = fixture("own-listing-requests");
const refusals = fixture("own-listing-refusals");
const actor = "did:plc:alice";

/** The member's own repository: one record per key, kept as the account server would. */
const records = new Map<string, { cid: string; value: unknown }>();
let writes = 0;
const address = (rkey: string) =>
  `at://${actor}/app.patchwork.directory.resource/${rkey}`;
const xrpc = (status: number, error: string) =>
  Object.assign(new Error(error), { status, error });
const stored = (rkey: string) => {
  const found = records.get(rkey);
  if (!found) throw xrpc(400, "RecordNotFound");
  return found;
};
const transport = {
  did: actor,
  createRecord: vi.fn(),
  getRecord: vi.fn(async ({ rkey }) => ({
    uri: address(rkey),
    ...stored(rkey),
  })),
  putRecord: vi.fn(async ({ rkey, record, swapRecord }) => {
    if (swapRecord && records.get(rkey)?.cid !== swapRecord)
      throw xrpc(400, "InvalidSwap");
    const cid = writes++ ? saved.cid : published.cid;
    records.set(rkey, { cid, value: record });
    return { uri: address(rkey), cid };
  }),
  deleteRecord: vi.fn(async ({ rkey, swapRecord }) => {
    if (records.get(rkey)?.cid !== swapRecord) throw xrpc(400, "InvalidSwap");
    records.delete(rkey);
  }),
} satisfies AtDirectoryRecordTransport;

/** The command table, with a rollback that forgets what its transaction added. */
const commands = new Map<string, Record<string, unknown>>();
let before = new Map(commands);
const query = vi.fn(async (sql: string, params: unknown[] = []) => {
  const rows = (found: unknown[]) => ({ rows: found, rowCount: found.length });
  const key = params.slice(0, 4).join(" ");
  if (sql === "BEGIN")
    before = new Map([...commands].map(([name, row]) => [name, { ...row }]));
  if (sql === "ROLLBACK") {
    commands.clear();
    before.forEach((row, name) => commands.set(name, row));
  }
  if (
    sql.includes("INSERT INTO http_idempotency_commands") &&
    !commands.has(key)
  ) {
    commands.set(key, {
      request_hash: params[4],
      status_code: null,
      response_body: null,
    });
  }
  if (sql.includes("FROM http_idempotency_commands"))
    return rows([commands.get(key)]);
  if (sql.includes("UPDATE http_idempotency_commands")) {
    Object.assign(commands.get(key)!, {
      status_code: params[4],
      response_body: JSON.parse(params[5] as string),
    });
  }
  return rows([]);
});
const pool = {
  query,
  connect: async () => ({ query, release: () => undefined }),
} as unknown as Pool;

const accepted = {
  statusCode: 200,
  body: { review: { decision: "accepted" } },
};
const reviewSubmission = vi.fn(
  async () => accepted as { statusCode: number; body: unknown },
);
const held = (name: string) =>
  reviewSubmission.mockResolvedValueOnce({
    statusCode: refusals[name].status,
    body: {
      review: {
        userReasonCode: refusals[name].code,
        userMessage: "Held for review.",
      },
    },
  });

describe("mobile own-listing contracts", () => {
  const server = createServer();
  let origin: string;
  beforeAll(async () => {
    vi.stubEnv("NODE_ENV", "test");
    vi.stubEnv("ATPROTO_SERVICE_DID", "did:example:patchwork-test");
    vi.stubEnv("API_DATA_SOURCE", "fixture");
    vi.stubEnv("API_PUBLIC_ORIGIN", "https://patchwork.test");
    const { createDirectoryResourceCommandHandler } =
      await import("../index.js");
    const authenticate = (request: IncomingMessage) =>
      authenticateRequest(request, {
        resolveSession: async () => ({ did: actor }),
        resolveRole: async () => "user",
      });
    const service = new DirectoryResourceCommandService(
      async () => new DirectoryResourceRecordClient(transport),
      createPublicSubmissionSafetyGate({
        reviewSubmission,
      } as unknown as ModerationGateway),
    );
    const handle = createDirectoryResourceCommandHandler(
      authenticate,
      async () => service,
      createProviderMutation(new PostgresIdempotencyExecutor(pool)),
    );
    server.on("request", (request, response) => {
      if (!handle(request, response, new URL(request.url ?? "/", origin)))
        response.writeHead(404).end();
    });
    await new Promise<void>((resolve) =>
      server.listen(0, "127.0.0.1", resolve),
    );
    const bound = server.address();
    if (!bound || typeof bound === "string") throw new Error("No test port");
    origin = "http://127.0.0.1:" + bound.port;
  }, 30000);
  beforeEach(() => {
    vi.clearAllMocks();
    records.clear();
    commands.clear();
    writes = 0;
    records.set("fictional-pantry", {
      cid: listing.cid,
      value: listing.record,
    });
  });
  afterAll(async () => {
    vi.unstubAllEnvs();
    await new Promise<void>((resolve) => server.close(() => resolve()));
  });

  const send = (
    method: string,
    body?: unknown,
    key = "mobile-listing-001",
    query = "",
  ) =>
    fetch(origin + "/at/directory-resources" + query, {
      method,
      body: body === undefined ? undefined : JSON.stringify(body),
      headers: {
        authorization: "Bearer member",
        "content-type": "application/json",
        "idempotency-key": key,
      },
    });
  const read = (uri: string) =>
    send("GET", undefined, "unused", "?uri=" + encodeURIComponent(uri));
  const refused = async (response: Response, name: string) => {
    expect({
      status: response.status,
      code: ((await response.json()) as { error: { code: string } }).error.code,
    }).toEqual(refusals[name]);
  };

  it("publishes once, however often the same request is sent", async () => {
    for (let attempt = 0; attempt < 2; attempt++) {
      const response = await send("POST", requests.publish);
      expect(response.status).toBe(201);
      expect(await response.json()).toEqual(published);
    }
    expect(transport.putRecord).toHaveBeenCalledTimes(1);
  });

  it("refuses a changed request under a key that already published", async () => {
    expect((await send("POST", requests.publish)).status).toBe(201);
    await refused(
      await send("POST", { ...requests.publish, name: "Fictional other name" }),
      "earlierTryPublished",
    );
    expect(transport.putRecord).toHaveBeenCalledTimes(1);
  });

  // The moderation service keeps the address it held suspended, so corrected text needs another one.
  it("reviews and publishes under an address made from the key", async () => {
    held("privateDetails");
    await refused(await send("POST", requests.publish), "privateDetails");
    const corrected = await send(
      "POST",
      { ...requests.publish, eligibilityNotes: "Walk in" },
      "mobile-listing-002",
    );
    expect(corrected.status).toBe(201);
    const calls: unknown[][] = reviewSubmission.mock.calls;
    const reviewed = calls.map(
      ([input]) => (input as { body: { subjectUri: string } }).body.subjectUri,
    );
    expect(reviewed[0]).not.toBe(reviewed[1]);
    expect(((await corrected.json()) as { uri: string }).uri).toBe(reviewed[1]);
  });

  it("reads, saves and deletes the listing", async () => {
    const found = await read(listing.uri);
    expect(found.status).toBe(200);
    expect(await found.json()).toEqual(listing);
    writes = 1;
    // The server keeps the creation time and the verification it has, whatever is sent.
    const response = await send("PUT", {
      ...requests.save,
      record: {
        ...requests.save.record,
        createdAt: "2030-01-01T00:00:00.000Z",
        verificationStatus: "unverified",
      },
    });
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual(saved);
    const deleted = await send("DELETE", {
      ...requests.remove,
      expectedCid: saved.cid,
    });
    expect(deleted.status).toBe(204);
    expect(await deleted.text()).toBe("");
    await refused(await read(listing.uri), "gone");
  });

  it("refuses with the listed codes", async () => {
    for (const name of ["emergency", "outsideUnitedStates"]) {
      held(name);
      await refused(await send("POST", requests.publish), name);
    }
    reviewSubmission.mockRejectedValueOnce(new Error("unreachable"));
    await refused(await send("PUT", requests.save), "safetyUnavailable");
    await refused(
      await send("PUT", { ...requests.save, expectedCid: "bafy-stale" }),
      "changedElsewhere",
    );
    await refused(
      await send("PUT", {
        ...requests.save,
        record: { ...requests.save.record, name: "" },
      }),
      "invalid",
    );
    transport.putRecord.mockRejectedValueOnce(xrpc(503, "Unavailable"));
    await refused(
      await send("POST", requests.publish),
      "accountServerUnavailable",
    );
    await refused(
      await read(listing.uri.replace(actor, "did:plc:bob")),
      "notTheOwner",
    );
  });
});
