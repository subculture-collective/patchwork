import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { savedDiscoveryInputSchema } from "@patchwork/shared";
import type { Pool } from "pg";
import { afterAll, beforeAll, describe, expect, it, vi } from "vitest";
import { SavedDiscoveryService } from "../saved-discovery-service.js";
import { authenticateRequest } from "./authenticated-request.js";
import { createSavedDiscoveryHandler } from "./saved-discovery-handler.js";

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
const list = fixture("saved-discovery");
const inputs = fixture("saved-discovery-inputs");
const changes = fixture("saved-discovery-changes");
const itemId = changes.saved.id;

/** What the database would answer: the stored rows, and whether a lookup or a change found one. */
let found = true;
let saved = 0;
const rows = list.items.map((item: Record<string, any>) => ({
  id: item.id,
  kind: item.kind,
  resource_uri: item.resourceUri ?? null,
  name: item.name ?? null,
  search: item.search ?? null,
  created_at: new Date(item.createdAt),
  alerts_enabled: item.alertsEnabled,
}));
const query = vi.fn(async (sql: string) => {
  if (sql.startsWith("SELECT s.*")) return { rows };
  if (sql.startsWith("SELECT count(*)")) return { rows: [{ count: saved }] };
  if (sql.startsWith("SELECT id FROM saved_discovery"))
    return { rows: [], rowCount: 0 };
  if (sql.includes("account_deactivations")) return { rows: [], rowCount: 0 };
  return { rows: [], rowCount: found ? 1 : 0 };
});
const pool = {
  query,
  connect: async () => ({ query, release: () => {} }),
} as unknown as Pool;

describe("mobile saved items HTTP contracts", () => {
  const server = createServer();
  let origin: string;
  beforeAll(async () => {
    const handle = createSavedDiscoveryHandler(
      new SavedDiscoveryService(pool),
      (request) =>
        authenticateRequest(request, {
          resolveSession: async () => ({ did: "did:plc:alice" }),
          resolveRole: async () => "user",
        }),
    );
    server.on("request", (request, response) => {
      if (!handle(request, response, new URL(request.url ?? "/", origin)))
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
  afterAll(
    async () => new Promise<void>((resolve) => server.close(() => resolve())),
  );

  const call = async (
    method: string,
    body?: unknown,
    path = "/account/saved-discovery",
  ) => {
    const response = await fetch(origin + path, {
      method,
      headers: {
        authorization: "Bearer member",
        "content-type": "application/json",
      },
      body: body ? JSON.stringify(body) : undefined,
    });
    return { status: response.status, body: await response.json() };
  };

  it("lists saved items in the shape the apps decode", async () => {
    expect(await call("GET")).toEqual({ status: 200, body: list });
    for (const item of list.items.filter(
      (entry: { kind: string }) => entry.kind === "search",
    )) {
      expect(
        savedDiscoveryInputSchema.parse({
          kind: "search",
          search: item.search,
        }),
      ).toBeTruthy();
    }
  });

  it("accepts what the apps send to save, without adding or dropping a field", async () => {
    for (const input of Object.values(inputs)) {
      expect(savedDiscoveryInputSchema.parse(input)).toEqual(input);
      expect(await call("PUT", input)).toMatchObject({ status: 200 });
    }
  });

  it("answers changes and refusals as the apps expect", async () => {
    const alerts = await call(
      "PUT",
      { id: itemId, enabled: true },
      "/account/saved-discovery/alerts",
    );
    expect(alerts).toEqual({ status: 200, body: changes.alerts });
    expect(await call("DELETE", { id: itemId })).toEqual({
      status: 200,
      body: changes.removed,
    });
    const refused = async (
      name: string,
      answer: Promise<{ status: number; body: any }>,
    ) => {
      const { status, body } = await answer;
      expect({ status, code: body.error.code }).toEqual(changes.refusals[name]);
    };
    await refused(
      "unsupportedZip",
      call("PUT", { kind: "search", search: { postalCode: "00000" } }),
    );
    await refused(
      "invalid",
      call("PUT", {
        kind: "search",
        search: { center: { lat: 41.8812, lng: -87.6298 } },
      }),
    );
    found = false;
    await refused("resourceGone", call("PUT", inputs.resource));
    await refused(
      "itemGone",
      call(
        "PUT",
        { id: itemId, enabled: true },
        "/account/saved-discovery/alerts",
      ),
    );
    saved = 200;
    await refused("limit", call("PUT", inputs.resource));
  });
});
