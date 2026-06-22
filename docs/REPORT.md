# TypeAhead — Project Report

A distributed search-typeahead system: prefix suggestions from a distributed
Redis cache backed by PostgreSQL, recency-aware trending, and batched writes,
seeded from a real 1M-query dataset.

**Stack:** Java 21 / Spring Boot 3 · PostgreSQL 16 · Redis 7 ×3 (app-level
consistent hashing) · Next.js + TypeScript · Docker Compose.

---

## 1. Architecture

```
                         ┌── Next.js UI (3000) ──┐
                         │  search box, trending  │
                         └───────────┬────────────┘
                                     │ /suggest /search /trending
                         ┌───────────▼────────────┐
                         │   Spring Boot API (8080)│
                         └───────────┬────────────┘
   READ (cache-aside)                │                WRITE (buffered)
        │                            │                      │
 ConsistentHashRouter        SuggestionService        SearchEventBuffer
        │  route(prefix)             │                  (in-memory map)
   ┌────▼────┬─────────┐        hit  │  miss                 │ every 30s
 Redis-1  Redis-2  Redis-3 ◄─────────┘    │            BatchAggregationService
 (cache, no persistence)                  ▼                  │
                                   ┌──────────────┐   upsert + 1 audit row/query
                                   │ PostgreSQL    │◄──────────┘ + invalidate prefixes
                                   │ (source of    │
                                   │  truth, 1M)   │   every 60s: decay recent_count
                                   └──────────────┘   → refresh trending
```

- **Read:** `GET /suggest` → cache-aside. Router hashes the prefix to one Redis
  node → hit returns; miss reads PostgreSQL (`LIKE 'prefix%'` on a `text_pattern_ops`
  index), populates the cache (5-min TTL), returns. Top 10, ranked.
- **Write:** `POST /search` appends to an in-memory count-map and returns instantly.
  Every 30 s the batch writer upserts aggregated counts to PostgreSQL and
  invalidates the affected prefix caches.
- **Trending:** every 60 s a job decays `recent_count` (×0.8) and recomputes the
  trending list, so spikes fade.
- **Source of truth:** PostgreSQL only. Redis is a disposable cache (persistence
  disabled); if a node dies, consistent hashing remaps ~1/N of keys and reads fall
  back to PostgreSQL — no data loss.

Backend packages: `hashing/` (ring + router), `cache/` (Redis clients + cache-aside),
`service/` (suggestion, buffer, batch, trending), `repository/`, `controller/`,
`scheduler/`, `model/`, `dto/`.

---

## 2. Dataset — source & loading

- **Source:** Microsoft **ORCAS** — real Bing query→click pairs.
  `https://msmarco.z22.web.core.windows.net/msmarcoranking/orcas.tsv.gz`
  (~315 MB gz, 18.8M rows, 10M distinct queries; non-commercial research license).
- **Counts:** the dataset has no explicit count, so we **aggregate** — the number
  of click rows per distinct query is its popularity. We load the **top 1,000,000**
  queries (≫ the 100k minimum).
- **Loading** (automatic, idempotent) — `docker/dataset-loader/load_orcas.sh`:
  1. skip if `query_frequency` already populated;
  2. download `orcas.tsv.gz` (cached; or set `ORCAS_LOCAL_PATH`);
  3. `zcat | cut -f2 | sort | uniq -c | sort -rn` → top-N (disk-backed external sort);
  4. `\copy` into `query_frequency(query_text, total_count)`.

```bash
cd docker && docker compose up --build   # loader runs before the backend starts
```

Schema: `query_frequency(query_text UNIQUE, total_count, recent_count, updated_at)`
and `search_events(query_text, created_at)`.

---

## 3. API

Base `http://localhost:8080` (UI proxies the same paths on `:3000`).

| Endpoint | Behaviour |
|----------|-----------|
| `GET /suggest?q=<prefix>&rank=<recency\|count>` | ≤10 prefix matches. `recency` (default) = `total_count + recent_count×100`; `count` = all-time. Handles empty/mixed-case/no-match → `{prefix, suggestions:[{text,count}]}`. |
| `POST /search` `{"query":"..."}` | Buffers the query (insert-if-new / increment), returns `{"message":"Searched"}`. |
| `GET /trending` | Top queries by decayed recent activity → `{trending:[{text,count}]}`. |
| `GET /cache/debug?prefix=<p>` | Owning cache node (consistent hashing) + `HIT`/`MISS`. |
| `GET /cache/stats` | `cacheHits, cacheMisses, cacheHitRate, bufferedSubmissions, databaseUpserts, writeReductionRatio`. |
| `GET /actuator/health` | `{"status":"UP"}`. |

Full examples in [API.md](API.md).

---

## 4. Design choices & trade-offs

- **PostgreSQL = source of truth, Redis = cache.** Splits durable-but-slow from
  fast-but-disposable. Redis persistence is off (a cache shouldn't own durability).
- **Prefix search = `LIKE 'p%'` on a `text_pattern_ops` B-tree** → indexed range
  scan, not a full scan. *Trade-off:* a cold miss on a very broad prefix (`a`) sorts
  a large set; a trie / precomputed top-K would avoid that — we rely on the cache
  instead (simplicity over peak-miss cost).
- **Distributed cache via client-side consistent hashing** (ring + 160 virtual
  nodes per node). Chosen over: *round-robin* (kills hit rate — same prefix would
  hit every node), *modulo* (remaps ~all keys when a node changes), *Redis Cluster*
  (heavier/opaque). Adding/removing a node remaps only ~1/N keys.
- **Cache-aside + 5-min TTL + targeted invalidation; write-around on writes.** Reads
  populate lazily; writes go to PostgreSQL and *delete* affected prefix keys (not
  write-through). TTL is the backstop. *Trade-off:* prefixes >6 chars and
  decay-driven reorderings converge over the TTL rather than instantly (avoids a
  cache-wide flush).
- **Batched writes via an in-memory count-map** (`ConcurrentHashMap<String,
  LongAdder>`) flushed every 30 s. Aggregates per distinct query, so memory is
  O(distinct), not O(submissions). Chosen over: *synchronous write per search*
  (DB on the hot path), *Kafka* (durability we don't need for approximate counts).
  *Trade-off:* a crash loses ≤30 s of un-flushed counts — acceptable since counts
  are approximate and PostgreSQL stays consistent.
- **Trending = recency-aware blend + decay.** `recent_count` accrues then decays
  ×0.8/min (~3-min half-life); `/suggest?rank=recency` blends it with all-time
  count. Chosen over a time-bucket sliding window (more precise, more code).
  *Trade-off:* exact decay constants are tunable, not theoretically optimal.
- **Honest limitation:** "distributed" cache is 3 containers on one host
  (demonstrates routing, not multi-machine HA); a *single hot prefix* still maps to
  one node (consistent hashing balances the keyspace, not per-key load).

---

## 5. Performance

Measured on the running stack (1M rows, 3 Redis nodes, laptop) via
`docker/bench/benchmark.sh`.

| Metric | Target | Measured |
|--------|--------|----------|
| Suggestion latency p95 | < 50 ms | **6.5 ms** (p50 2.7, p99 13.7, mean 3.3) |
| Cache hit rate (steady-state) | > 90 % | **~91 %** (500 hits / 46 misses) |
| Batch write reduction | reduce DB writes | **~45× fewer** (302 submissions → 7 upserts; up to 60×/flush) |
| Top suggestions | 10 | 10 |
| Batch flush interval | 30 s | 30 s |

**Basic vs recency ranking** (prefix `weath`, after 60 recent searches of "weather
radar"): in `rank=count` it stays #5; in `rank=recency` it jumps to **#2**,
overtaking three queries with ~2× its all-time count — then fades as decay runs.

DB load: each suggestion cache miss = 1 read; writes happen only on the 30 s tick
(upsert + one audit row per distinct query), never on the request path.

> Hit rate is steady-state (warmed cache, repeated popular prefixes). The live
> `/cache/stats` counter is cumulative and reads lower under cold/exploratory
> browsing — every distinct prefix's first touch is a miss by design — and climbs
> back above 90 % as popular prefixes repeat.

---

*Deeper detail:* [ARCHITECTURE.md](ARCHITECTURE.md) (decisions + full audit) ·
[DESIGN_RATIONALE.md](DESIGN_RATIONALE.md) (constraint-driven derivation) ·
[API.md](API.md) · [PERFORMANCE.md](PERFORMANCE.md) · [README.md](../README.md) (setup).
