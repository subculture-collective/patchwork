import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import {
  afterAll,
  beforeAll,
  beforeEach,
  describe,
  expect,
  it,
  vi,
} from "vitest";
import { TravelService } from "../travel-service.js";
import { toPublicError } from "./error-response.js";
import { createTravelHandler } from "./travel-handler.js";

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
const requests = fixture("travel-requests");
const plan = fixture("travel-plan");
const refusals = fixture("travel-refusals");

/** The router's answer that the service turns into travel-plan.json. */
const routed = {
  data: {
    planConnection: {
      routingErrors: [],
      edges: plan.itineraries.map((itinerary: any) => ({
        node: {
          start: itinerary.startTime,
          end: itinerary.endTime,
          duration: itinerary.durationSeconds,
          walkDistance: itinerary.walkDistanceMeters,
          legs: itinerary.legs.map((leg: any) => ({
            mode: leg.mode,
            startTime: Date.parse(leg.startTime),
            endTime: Date.parse(leg.endTime),
            duration: leg.durationSeconds,
            distance: leg.distanceMeters,
            from: { name: leg.from },
            to: { name: leg.to },
            route: leg.route ? { shortName: leg.route, longName: null } : null,
          })),
        },
      })),
    },
  },
};
const answer =
  (body: unknown, status = 200) =>
  async () =>
    new Response(JSON.stringify(body), { status });

let destinations: unknown[] = [];
const fetcher = vi.fn<typeof fetch>();
const service = new TravelService(
  {
    query: async () => ({ rowCount: destinations.length, rows: destinations }),
  } as never,
  "http://router.invalid/graphql",
  fetcher,
);

describe("mobile travel HTTP contracts", () => {
  const handler = createTravelHandler(service);
  const server = createServer((request, response) => {
    if (
      !handler(
        request,
        response,
        new URL(request.url ?? "/", "http://localhost"),
      )
    )
      response.writeHead(404).end();
  });
  let origin = "";
  beforeAll(async () => {
    await new Promise<void>((resolve) =>
      server.listen(0, "127.0.0.1", resolve),
    );
    const address = server.address();
    if (!address || typeof address === "string")
      throw new Error("No test port");
    origin = `http://127.0.0.1:${address.port}`;
  });
  afterAll(async () => {
    await new Promise<void>((resolve) => server.close(() => resolve()));
  });
  beforeEach(() => {
    destinations = [{ latitude: "41.9", longitude: "-87.65" }];
    fetcher.mockReset().mockImplementation(answer(routed));
  });

  // As the Android app sends it: no session, cookie or idempotency key.
  const send = async (body: unknown) => {
    const response = await fetch(`${origin}/travel/plan`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify(body),
    });
    return { status: response.status, body: (await response.json()) as any };
  };
  const expectRefusal = async (body: unknown, name: string) => {
    const response = await send(body);
    expect({ status: response.status, code: response.body.error.code }).toEqual(
      refusals[name],
    );
  };

  it("answers the app requests with the plan fixture", async () => {
    for (const name of ["departAt", "arriveBy"]) {
      expect(await send(requests[name])).toEqual({ status: 200, body: plan });
    }
    const sent = JSON.parse(String(fetcher.mock.calls[1]![1]?.body));
    expect(sent.variables.dateTime).toEqual({
      latestArrival: requests.arriveBy.dateTime,
    });
  });

  it("takes a starting point only inside the covered area", async () => {
    const [south, north] = requests.coveredArea.latitude;
    const [west, east] = requests.coveredArea.longitude;
    const from = (latitude: number, longitude: number) => ({
      ...requests.departAt,
      origin: { latitude, longitude },
    });
    for (const [latitude, longitude] of [
      [south, west],
      [north, east],
    ]) {
      expect((await send(from(latitude, longitude))).status).toBe(200);
    }
    for (const [latitude, longitude] of [
      [south - 0.01, west],
      [north + 0.01, west],
      [south, west - 0.01],
      [south, east + 0.01],
    ]) {
      await expectRefusal(from(latitude, longitude), "invalidRequest");
    }
  });

  it("accepts a time in the past", async () => {
    expect(
      (await send({ ...requests.departAt, dateTime: "2000-01-01T00:00:00Z" }))
        .status,
    ).toBe(200);
  });

  it("refuses with the codes the app explains", async () => {
    fetcher.mockImplementation(answer({}, 500));
    await expectRefusal(requests.departAt, "unavailable");
    fetcher.mockImplementation(
      answer({
        data: {
          planConnection: {
            routingErrors: [{ description: "No route" }],
            edges: [],
          },
        },
      }),
    );
    await expectRefusal(requests.departAt, "invalidResponse");
    destinations = [];
    await expectRefusal(requests.departAt, "destinationUnavailable");
  });

  it("refuses a ninth request while eight are running", async () => {
    const waiting: Array<(response: Response) => void> = [];
    fetcher.mockImplementation(
      () =>
        new Promise<Response>((resolve) => {
          waiting.push(resolve);
        }),
    );
    const running = Array.from({ length: 8 }, () =>
      service.plan(requests.departAt),
    );
    await vi.waitFor(() => expect(waiting).toHaveLength(8));
    await expectRefusal(requests.departAt, "busy");
    waiting.forEach((resolve) => resolve(new Response(JSON.stringify(routed))));
    await Promise.all(running);
  });

  it("gives up on a router that does not answer", async () => {
    vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
    try {
      fetcher.mockImplementation(
        (_, init) =>
          new Promise<Response>((_resolve, reject) => {
            init?.signal?.addEventListener("abort", () =>
              reject(new Error("aborted")),
            );
          }),
      );
      const failed = service
        .plan(requests.departAt)
        .catch((error: unknown) => toPublicError(error, "request"));
      await vi.advanceTimersByTimeAsync(10_000);
      expect(await failed).toMatchObject({
        statusCode: refusals.timeout.status,
        body: { error: { code: refusals.timeout.code } },
      });
    } finally {
      vi.useRealTimers();
    }
  });
});
