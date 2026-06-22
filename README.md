# TypeAhead

A distributed search typeahead system (à la Google Autocomplete): prefix
suggestions served from a distributed Redis cache with a PostgreSQL fallback,
recency-aware **trending**, and a buffered/**batched** write path that feeds
search popularity back into the data — seeded from a **real 1M-query dataset**.

## Architecture

```
Read:   Browser → Next.js → Spring Boot → ConsistentHashRouter → Redis node
                                                       ↘ (miss) PostgreSQL → populate cache
Write:  Browser → Spring Boot → in-memory buffer → (every 30s) batch upsert → PostgreSQL
                                                       ↘ invalidate affected prefix caches
Trend:  (every 60s) decay recent_count → recompute trending → refresh cache
```

- **PostgreSQL** is the only source of truth. **Redis** is a cache only.
- Three **standalone** Redis nodes; ownership is decided by **app-level consistent
  hashing**, not Redis Cluster and never round-robin — the same prefix always
  routes to the same node.
- Cache-aside with a 5-minute TTL; affected prefixes are invalidated after each
  batch write.

| Component | Stack |
|-----------|-------|
| Backend   | Java 21, Spring Boot 3, Maven, Lettuce |
| Frontend  | Next.js, React, TypeScript |
| Storage   | PostgreSQL 16 |
| Cache     | Redis 7 ×3 (app-level consistent hashing) |

**Docs:** [ARCHITECTURE.md](docs/ARCHITECTURE.md) (design decisions + audit) ·
[DESIGN_RATIONALE.md](docs/DESIGN_RATIONALE.md) (why each piece exists) ·
[API.md](docs/API.md) (endpoints) · [PERFORMANCE.md](docs/PERFORMANCE.md) (latency / hit
rate / write reduction).

## Real data: Microsoft ORCAS

Suggestions are seeded from the **[ORCAS](https://microsoft.github.io/msmarco/ORCAS)**
dataset (real Bing query→click pairs). The loader downloads `orcas.tsv.gz`, counts
rows per distinct query (a click-popularity proxy), and loads the **top 1,000,000**
queries into `query_frequency` (≫ the 100k minimum). No synthetic data is used.

> ORCAS is licensed for **non-commercial research use only**. This project is
> educational; review the dataset terms before any other use.

## Run it

```bash
cd docker
docker compose up --build
```

Startup order is automatic: Postgres initializes the schema → the
`dataset-loader` downloads and loads ORCAS (heavy on first run: ~315 MB download +
a few minutes of sorting; cached afterwards) → backend → frontend.

- **Frontend (UI):** http://localhost:3000
- **API:** http://localhost:8080/suggest?q=how
- **Health:** http://localhost:8080/actuator/health

To skip the download, drop a pre-fetched `orcas.tsv.gz` onto the `orcasdata`
volume and set `ORCAS_LOCAL_PATH` in `docker-compose.yml`.

### Port conflicts

Defaults are Postgres 5432, frontend 3000, backend 8080. If one is already in use
on your host, copy `docker/.env.example` to `docker/.env` and edit the
`*_HOST_PORT` values (the `.env` is gitignored, so it stays machine-local). Redis
is **not** published to the host at all.

### Exposure / security

Local-dev posture: **Redis is internal-only** (exposing it invites cross-protocol
HTTP probes Redis logs as a "possible SECURITY ATTACK"); Postgres/backend/frontend
publish to **`127.0.0.1` only**; Redis persistence is disabled (it's a cache).
Inspect Redis with `docker compose exec redis-node-1 redis-cli ...`.

## API

| Endpoint | Purpose |
|----------|---------|
| `GET /suggest?q=<prefix>&rank=<recency\|count>` | Top-10 suggestions; `recency` (default) = recency-aware, `count` = all-time |
| `POST /search` `{"query":"..."}` | Buffers the query; returns `{"message":"Searched"}` |
| `GET /trending` | Queries with the most recent (decayed) activity |
| `GET /cache/debug?prefix=<prefix>` | Which node owns the prefix + HIT/MISS |
| `GET /cache/stats` | Cache hit rate + batch write-reduction counters |

Full details and examples in [API.md](docs/API.md).

## Verify

```bash
# Suggestions (second call is a Redis cache hit). Try both rankings:
curl 'http://localhost:8080/suggest?q=iph'              # recency-aware (default)
curl 'http://localhost:8080/suggest?q=iph&rank=count'   # all-time popularity

# Consistent hashing: which node owns "iph", and is it cached?
curl 'http://localhost:8080/cache/debug?prefix=iph'
# Inspect it on the owning node (Redis is internal-only):
docker compose exec redis-node-2 redis-cli get "suggest:rec:iph"

# Submit a search; after the 30s flush total_count increases and it can trend:
curl -XPOST localhost:8080/search -H 'Content-Type: application/json' -d '{"query":"how to tie a tie"}'
curl 'http://localhost:8080/trending'

# Performance report (latency p95, hit rate, write reduction):
bash docker/bench/benchmark.sh
```

## How the assignment requirements are met

- **Suggestions** — `/suggest` returns ≤10 prefix matches sorted by count;
  handles empty/missing/mixed-case/no-match; UI debounces (150 ms).
- **Search submission** — `/search` returns `{"message":"Searched"}` and
  upserts the count (insert if new, increment if existing).
- **Distributed cache + consistent hashing** — `hashing/` ring over 3 standalone
  Redis nodes; `/cache/debug` shows routing + hit/miss; TTL + targeted invalidation.
- **Trending** — recency-aware ranking (`total_count + recent_count × boost`) with
  ×0.8/min decay so spikes fade; `/trending` + the `rank` toggle in the UI. See
  [PERFORMANCE.md §4](docs/PERFORMANCE.md) for a basic-vs-recency demonstration.
- **Batch writes** — buffer → aggregate → 30 s flush; ~40–60× fewer DB writes
  (`/cache/stats`); failure trade-offs in [ARCHITECTURE.md §9](docs/ARCHITECTURE.md).
- **UI** — search box, live dropdown, keyboard navigation, Enter/Search submit,
  "Searched" response, trending section, loading/error states.

## Layout

```
backend/    Spring Boot service (com.typeahead.*)
frontend/   Next.js app (App Router; views/components/hooks/services/types)
docker/     compose, Postgres schema, ORCAS loader, bench/benchmark.sh
docs/       ARCHITECTURE · DESIGN_RATIONALE · API · PERFORMANCE · REPORT
```

## Demo Video


[mov](https://github.com/user-attachments/assets/2da55faf-8033-4b7c-8a75-1f08776d2b53)

