# Phase 3 ingestion, indexing, query, and ranking (P3.1-P3.4)

This document captures the Phase 3 implementation scope for roadmap issue #41.

## Modules

- Ingestion + normalization: `packages/shared/src/firehose.ts`
- Indexing + query: `packages/shared/src/discovery.ts`
- Ranking pipeline: `packages/shared/src/ranking.ts`
- Indexer adapter: `services/indexer/src/pipeline.ts`
- API adapter: `services/api/src/query-service.ts`

## Firehose consumer and normalization

`FirehoseConsumer` ingests event envelopes with:

- `seq`
- `action` (`create | update | delete`)
- `uri`
- `collection`
- optional record payload

Normalization outputs deterministic `eventId`s (`${seq}:${uri}:${action}`), classifies failures as:

- `MALFORMED_EVENT`
- `PARTIAL_EVENT`
- `VALIDATION_FAILED`

Replay uses identical fixture streams and yields byte-equivalent normalized event arrays.

## Live checkpoint recovery

The consumer reports the highest sequence it observed. Synchronous ingestion
and fixture replay cannot advance the restart cursor. The live pipeline advances
its applied cursor only after every projection, lifecycle reconciliation and
quarantine write in a batch succeeds. Stream cursors can be sparse.

While a batch is unresolved, the runtime pauses freshness heartbeats and the
pipeline rejects later records and control cursors. Retry the same batch,
restart from the checkpoint store, or reconnect: a source that delivers again
everything after its last acknowledged position clears the unresolved batch.
Shutdown flushes only applied progress. The saved cursor can trail applied progress until an interval or shutdown
save succeeds. A crash after a failed save replays already committed writes,
so projection writes must remain idempotent.

## Index strategy

`DiscoveryIndexStore` maintains in-memory indexes:

- **Geo buckets** (approximate only)
- **Full-text term index**
- **Category index**
- **Status index**
- **Urgency index**

Lifecycle behavior:

- `create` -> insert record and index terms
- `update` -> remove previous terms, re-index latest payload
- `delete` -> remove record from all indexes

No exact coordinates are emitted through query outputs; map/feed responses contain only quantized approximate coordinates.

## Query APIs

API routes:

- `GET /query/map`
- `GET /query/feed`
- `GET /query/directory`

Supported server-side filters:

- `radiusKm`
- `category`
- `urgency`
- `freshnessHours`
- `status`
- `searchText`
- `page`, `pageSize`

Directory search text matches everyday English and Spanish words to the wording publishers use, for
example "groceries" or "despensa" to "pantry". The vocabulary is `packages/shared/src/search-words.ts`;
add a word there when a common search finds nothing. Other words match any part of the listing text.
The stored column `search_words` (indexer migration 0019) keeps a nationwide search near 0.1 seconds.

Validation errors return a consistent `INVALID_QUERY` shape with issue details.

## Listing pages

Each listing from a public source has a page at `/places/<id>`, where `<id>` is the last part of its URI.

- nginx in the web image asks the API for `GET /pages/place?id=<id>` and inserts the app's `<head>` (`dist/shell/head.html`, written by `prerender.mjs`). The page carries the listing's title, description, link preview and plain text, then the app loads and takes over.
- If the API is away, nginx answers 503 with the app itself.
- `/sitemap-places.xml` lists the pages offered to search engines. Every other page says `noindex`.
- Search engines get Chicago-area listings only. Shelters, library branches, Vivery listings and addresses in doubt are left out. The rule is the `searchable` query in `services/api/src/http/place-page-handler.ts`.

## Ranking formula and tunables

Ranking is deterministic and computed in query path (`map` + `feed`) using:

- Distance band score
- Recency decay score
- Trust score

Weights (`packages/shared/src/ranking.ts`):

- `distanceBand = 0.45`
- `recency = 0.35`
- `trust = 0.20`

Distance bands:

- `<= 2km => 1.00`
- `<= 5km => 0.82`
- `<= 10km => 0.66`
- `<= 25km => 0.48`
- `> 25km => 0.30`

Recency uses exponential decay with half-life `24h`.

Tie-breaking order:

1. `finalScore` descending
2. `updatedAt` descending
3. `uri` ascending

## Test coverage

- `packages/shared/src/firehose.test.ts`
- `packages/shared/src/discovery.test.ts`
- `packages/shared/src/ranking.test.ts`
- Historical Phase 3 fixture tests were removed during the 2026-07-10 pruning pass; retained coverage lives in shared firehose/discovery tests, indexer checkpoint tests, and PostgreSQL query tests.

These cover malformed/partial events, deterministic replay, index lifecycle updates, filter correctness, pagination stability, ranking determinism, and regression-sensitive ordering.
