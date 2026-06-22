# ARCHITECTURE.md

Design rationale and system audit for the TypeAhead backend. Every significant
decision is recorded with **what** we did, **where** it lives in the code, **why**
we chose it, and **which alternatives we rejected and why**. Frontend visual/UX
design is intentionally out of scope.

> Scope note: suggestions, distributed cache, batch writes, **and recency-aware
> trending** are implemented. Still deferred: personalization, multi-region,
> Kafka/bloom filters. Trending specifics are in §5.6.

---

## 1. System at a glance

```
READ  (must be fast, < 50 ms target)
  Browser → Next proxy → SuggestionController → SuggestionService
        → PrefixSuggestionCache → ConsistentHashRouter → one Redis node
                                        │ hit → return
                                        │ miss ↓
                                        └→ QueryFrequencyRepository (Postgres)
                                           → populate cache (TTL) → return

WRITE  (must not slow the request; counts may be approximate)
  Browser → SearchController → SearchSubmissionService → SearchEventBuffer (RAM)
        … every 30 s …
  BatchWriteScheduler → BatchAggregationService
        → upsert query_frequency  + insert search_events  + invalidate prefixes
```

Two independent paths with very different requirements drive almost every
decision below: **reads are latency-critical and cacheable; writes are
high-volume, tolerant of delay, and only need eventual aggregate correctness.**

---

## 2. Storage & source of truth

### 2.1 PostgreSQL is the only source of truth; Redis is a pure cache

- **Where:** entities [QueryFrequency.java](../backend/src/main/java/com/typeahead/model/QueryFrequency.java), [SearchEvent.java](../backend/src/main/java/com/typeahead/model/SearchEvent.java); cache treated as disposable in [PrefixSuggestionCache.java](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java); Redis persistence explicitly **disabled** in [docker-compose.yml:30](../docker/docker-compose.yml#L30).
- **Why:** a typeahead system reads far more than it writes and can tolerate a
  cold cache, but it cannot tolerate losing the popularity data. Splitting "fast
  but disposable" (Redis) from "durable but slower" (Postgres) lets each layer be
  tuned for one job. If every Redis node vanished, the system still works (slower)
  and loses nothing.
- **Alternatives rejected:**
  - *Redis as primary store (RDB/AOF persistence):* rejected — makes a cache
    responsible for durability, conflates two concerns, and Redis durability is
    weaker than a RDBMS. We deliberately run Redis with `--save "" --appendonly no`.
  - *In-memory trie/automaton in the app process:* fastest possible lookups, but
    not durable, not shareable across instances, and 1M+ entries bloat the heap.
    A trie is a strong future optimization *in front of* Postgres, not a
    replacement for the source of truth.

### 2.2 Prefix lookup = SQL `LIKE 'prefix%'` over a `text_pattern_ops` B-tree

- **Where:** query [QueryFrequencyRepository.java:14](../backend/src/main/java/com/typeahead/repository/QueryFrequencyRepository.java#L14) (`findTop10ByQueryTextStartingWithOrderByTotalCountDesc`); index [01_schema.sql:18-20](../docker/postgres/initdb/01_schema.sql#L18-L20); ordering index [01_schema.sql:23-24](../docker/postgres/initdb/01_schema.sql#L23-L24).
- **Why:** `LIKE 'prefix%'` is a *range scan* on a B-tree — but only if the index
  uses the `text_pattern_ops` operator class (the default collation-aware index
  can't serve `LIKE`). With that index, the DB jumps straight to the matching
  range instead of scanning 1M rows. This is the single most important indexing
  decision for hitting the latency target on cache misses.
- **Alternatives rejected:**
  - *`ILIKE` / `lower()` functional index:* avoided by normalizing input to
    lowercase instead (see §6.1) — simpler, and one index instead of two.
  - *Trigram (`pg_trgm`) index:* designed for substring/fuzzy search, heavier and
    unnecessary for strict prefix matching.
  - *Elasticsearch / dedicated search engine:* enormous operational weight for an
    educational MVP; prefix-by-popularity is trivially expressible in SQL.
  - *Redis sorted sets per prefix:* would push ranking into the cache and require
    materializing every prefix — large write amplification on ingest; the cache
    stays a simple key→list instead.

### 2.3 Schema owned by Postgres `initdb`, validated (not generated) by JPA

- **Where:** DDL [01_schema.sql](../docker/postgres/initdb/01_schema.sql) mounted at first boot; Hibernate set to `ddl-auto: validate` in [application.yml:12](../backend/src/main/resources/application.yml#L12).
- **Why:** one authoritative place for the schema (raw SQL the loader and DB both
  see), and `validate` makes the app *fail fast* on startup if the entities and
  tables ever drift — without letting Hibernate silently mutate production schema.
- **Alternatives rejected:**
  - *`ddl-auto: update`/`create`:* convenient but lets the ORM own schema, risks
    accidental destructive changes, and produces index/column types we don't
    control (e.g. it would not create the `text_pattern_ops` index).
  - *Flyway/Liquibase migrations:* the right tool once the schema evolves over
    many versions; overkill for a single fixed schema, and it would compete with
    the loader for "who creates the tables."

---

## 3. The distributed cache — the core decision

### 3.1 Three standalone Redis nodes + **application-level consistent hashing**

- **Where:** node list in [application.yml:32-41](../backend/src/main/resources/application.yml#L32-L41); ring + router built in [RedisClusterConfiguration.java:39-46](../backend/src/main/java/com/typeahead/configuration/RedisClusterConfiguration.java#L39-L46); routing in [ConsistentHashRouter.java:15](../backend/src/main/java/com/typeahead/hashing/ConsistentHashRouter.java#L15); used on every read/write in [PrefixSuggestionCache.java:74](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java#L74).

**Why distribute at all?** A single cache node is a single point of (a) failure,
(b) memory ceiling, and (c) throughput ceiling. Sharding the keyspace across N
nodes means each node holds ~1/N of the data and serves ~1/N of the traffic, and
losing one node only cold-misses ~1/N of prefixes (the rest stay hot). This is
the whole point of the exercise — demonstrating horizontal cache scaling.

**Why client-side consistent hashing instead of other distribution schemes?**

- **Alternatives rejected:**
  - *Round-robin / random node per request:* **explicitly forbidden by design.**
    The same prefix would land on different nodes on different requests, so each
    node would cache every prefix → no memory savings, near-0 hit rate after the
    first miss, and N× the DB load. Consistent hashing guarantees *the same prefix
    always maps to the same node* (proven in [ConsistentHashRouterTest.java](../backend/src/test/java/com/typeahead/hashing/ConsistentHashRouterTest.java)).
  - *Plain modulo hashing (`hash(key) % N`):* deterministic, but adding/removing a
    node remaps **almost every** key (the modulus changes), causing a cache-wide
    stampede against Postgres. Consistent hashing remaps only ~1/N of keys on
    membership change — see §3.2.
  - *Redis Cluster (server-side sharding):* a real option, but it bundles sharding
    *and* gossip *and* failover into a heavier operational unit, and the routing
    becomes opaque. The assignment was specifically to implement and reason about
    the routing ourselves, so app-level hashing makes the mechanism explicit and
    testable. (Note the honest naming caveat in §9.)
  - *Single Redis with replicas:* gives availability but not keyspace partitioning
    — one node still holds the entire dataset and absorbs all writes.

### 3.2 Ring implementation: `TreeMap` + 160 virtual points per node + MD5

- **Where:** [HashRing.java](../backend/src/main/java/com/typeahead/hashing/HashRing.java) — virtual points [:17](../backend/src/main/java/com/typeahead/hashing/HashRing.java#L17) and [:26](../backend/src/main/java/com/typeahead/hashing/HashRing.java#L26); clockwise lookup via `ceilingEntry` with wrap-around [:35-37](../backend/src/main/java/com/typeahead/hashing/HashRing.java#L35-L37); hash function [:44](../backend/src/main/java/com/typeahead/hashing/HashRing.java#L44).
- **Why a `TreeMap`:** the ring is a sorted map of `hash → node`; "first node
  clockwise from `hash(key)`" is exactly `ceilingEntry`, an O(log V) lookup, with
  `firstEntry` to wrap past the top of the ring. Simple, allocation-free, correct.
- **Why 160 virtual points per node:** with only 3 physical nodes, placing each at
  a single ring position would distribute keys very unevenly (whoever owns the
  biggest arc gets most traffic). Replicating each node to many pseudo-random
  positions smooths the load — verified by the distribution test, which asserts
  all three nodes get a fair share over 10k keys. 160 is the well-known
  Ketama/`libketama` value and a good balance of evenness vs ring size.
- **Why MD5:** we need a *well-distributed*, *stable*, *non-cryptographic-strength-
  irrelevant* hash to scatter points around a 64-bit ring. MD5 is uniform and in
  the JDK with no dependency. Security is irrelevant here (no adversary, no
  secrets) so MD5's cryptographic weakness doesn't matter.
- **Alternatives rejected:**
  - *`String.hashCode()`:* 32-bit and poorly distributed for short similar strings
    (prefixes like "ip", "iph" cluster), which would unbalance the ring.
  - *Rendezvous (HRW) hashing:* equally valid and avoids virtual nodes, but lookup
    is O(N) per key (hash key against every node) and it's less familiar; for a
    teaching implementation the ring is the canonical illustration.
  - *MurmurHash/xxHash:* faster and great, but pulls in a dependency for a hash
    that runs once per request on a short string — not worth it.

### 3.3 Cache-aside (lazy population), not read-/write-through

- **Where:** [SuggestionService.getSuggestionsForPrefix](../backend/src/main/java/com/typeahead/service/SuggestionService.java#L30) — try cache, on miss hit DB [:47](../backend/src/main/java/com/typeahead/service/SuggestionService.java#L47) then `populate`; cache get/populate in [PrefixSuggestionCache.java](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java).
- **Why:** cache-aside only ever caches prefixes people actually search, so memory
  tracks the working set, and the application — not the cache library — owns the
  fallback logic. It's the standard pattern for read-heavy, partially-cacheable
  data.
- **Alternatives rejected:**
  - *Read-through cache:* requires the cache layer to know how to load from
    Postgres; couples concerns and is harder with a hand-rolled per-node client.
  - *Write-through / write-behind for the cache:* the "writes" here are popularity
    increments, not suggestion-list edits, so there is nothing to write *through*
    to the cache on submit; instead we *invalidate* affected prefixes (§5.3).
  - *Cache warming on startup:* considered and dropped for the MVP (kept simple) —
    lazy population is enough and avoids a slow boot that pre-loads prefixes nobody
    may search.

### 3.4 TTL + targeted invalidation, never a full flush

- **Where:** TTL constant [Constants.java:18](../backend/src/main/java/com/typeahead/configuration/Constants.java#L18) (5 min), applied via Redis `PX` in [RedisCacheNodeClient.java:34](../backend/src/main/java/com/typeahead/cache/RedisCacheNodeClient.java#L34); targeted invalidation in [BatchAggregationService.invalidateAffectedPrefixes](../backend/src/main/java/com/typeahead/service/BatchAggregationService.java#L71).
- **Why two mechanisms:** TTL is the *safety net* — even if invalidation logic
  misses something, no entry is stale longer than 5 minutes. Targeted invalidation
  is the *freshness mechanism* — after a batch write we delete only the prefixes
  whose counts actually changed, so popular results reflect new data within one
  batch cycle without nuking the whole cache.
- **Alternatives rejected:**
  - *Flushing the whole cache after each batch:* would cause a thundering-herd of
    DB misses every 30 s. The design rule is "invalidate only affected prefixes."
  - *No TTL (invalidate-only):* a single missed invalidation would serve stale
    results forever. TTL bounds the blast radius of any bug.
  - *Very short TTL instead of invalidation:* would either be too short (low hit
    rate) or too long (stale); decoupling correctness (invalidation) from safety
    (TTL) is cleaner.

### 3.5 Redis client: Lettuce, one connection per node, hand-managed

- **Where:** [RedisCacheNodeClient.java:21](../backend/src/main/java/com/typeahead/cache/RedisCacheNodeClient.java#L21) (one `RedisClient`/connection per node); lifecycle owned by [RedisNodeClients.java](../backend/src/main/java/com/typeahead/cache/RedisNodeClients.java), closed via the bean's `destroyMethod` in [RedisClusterConfiguration.java:39](../backend/src/main/java/com/typeahead/configuration/RedisClusterConfiguration.java#L39).
- **Why:** our distribution model needs *N distinct, individually-addressable
  connections* (one per shard) and explicit control over which node a key goes to.
  A single thin wrapper exposing `get/setWithTtl/delete` is all the cache needs.
  Lettuce connections are thread-safe and multiplex commands, so one connection
  per node is sufficient — no pool required.
- **Alternatives rejected:**
  - *Spring Data `RedisTemplate`/`RedisConnectionFactory`:* assumes one logical
    Redis target and hides connection routing — the opposite of what app-level
    sharding needs. We'd be fighting the abstraction to address three nodes.
  - *Jedis:* synchronous and *not* thread-safe per connection, so it would force a
    connection pool per node for concurrency. Lettuce (Netty, async-capable,
    thread-safe) is simpler here.
  - *Redisson:* high-level distributed objects — far more than a key→string cache
    needs.

---

## 4. Read path specifics

- **Top-10 cap:** [QueryFrequencyRepository.java:14](../backend/src/main/java/com/typeahead/repository/QueryFrequencyRepository.java#L14) returns at most 10 (`MAX_SUGGESTIONS`, [Constants.java:21](../backend/src/main/java/com/typeahead/configuration/Constants.java#L21)). Bounds payload size, ranking cost, and cache entry size; matches the product target of 10 suggestions.
- **Ranking is pushed into the indexed SQL query**, not a separate service. Two
  modes (selected by `?rank=`): basic `ORDER BY total_count DESC`, and the
  recency-aware blend `ORDER BY total_count + recent_count × RECENCY_BOOST DESC`
  ([repo](../backend/src/main/java/com/typeahead/repository/QueryFrequencyRepository.java#L18-L25)). The two modes cache under separate keys (`suggest:pop:` / `suggest:rec:`).
- **Cache value = JSON array of `{text,count}`:** stored as a single string per
  prefix key so a hit is one `GET` + one deserialize. Simple and atomic.

---

## 5. Write path specifics

### 5.1 Submit is buffered in memory, never a synchronous DB write

- **Where:** [SearchSubmissionService.submitSearch](../backend/src/main/java/com/typeahead/service/SearchSubmissionService.java#L17) → [SearchEventBuffer](../backend/src/main/java/com/typeahead/service/SearchEventBuffer.java); the controller returns immediately.
- **Why:** search submissions are frequent and individually unimportant; what
  matters is the *aggregate* count. Writing each one synchronously would put DB
  latency and lock contention on a hot, user-facing path. Buffering makes submit
  O(1) in memory and decouples write volume from DB write volume.
- **Alternatives rejected:**
  - *Synchronous `UPDATE` per submit:* a DB round-trip + row lock on every
    keystroke-driven search; would not meet latency goals and would hammer one row
    for a popular query.
  - *Kafka / message queue:* the correct industrial answer for durability and
    cross-instance aggregation, and it's listed as a future addition — but it adds
    a broker, serialization, and consumer infrastructure that the MVP doesn't need
    to demonstrate batched writes.

### 5.2 Periodic batch flush every 30 s via Spring `@Scheduled`

- **Where:** [BatchWriteScheduler.java:17](../backend/src/main/java/com/typeahead/scheduler/BatchWriteScheduler.java#L17) (`fixedDelay = 30_000, initialDelay = 30_000`); work in [BatchAggregationService.flushBufferedCounts](../backend/src/main/java/com/typeahead/service/BatchAggregationService.java#L47), made atomic with `@Transactional` [:46](../backend/src/main/java/com/typeahead/service/BatchAggregationService.java#L46).
- **Why `fixedDelay`:** it measures the gap *between* flush completions, so a slow
  flush can never overlap the next one (no concurrent flushes on the same buffer).
  30 s matches the design's "batch flush interval" target and bounds staleness.
- **Why drain → group → one upsert per distinct query:** the buffer is drained to
  a list [:48](../backend/src/main/java/com/typeahead/service/BatchAggregationService.java#L48), collapsed to counts with `groupingBy`, and applied as additive
  upserts. Many submissions of the same query become a single `+N`.
- **Alternatives rejected:**
  - *`cron`/Quartz:* fixed-rate wall-clock scheduling risks overlapping runs and
    needs a scheduler we don't otherwise use. `fixedDelay` is the simplest correct
    choice for a single-node periodic drain.
  - *Flush-on-size threshold:* more responsive under load, but adds a second
    trigger path and concurrency concerns; time-based alone is adequate for the
    MVP and easy to reason about.

### 5.3 Cache invalidation derived from changed queries, bounded by prefix length

- **Where:** [BatchAggregationService.invalidateAffectedPrefixes](../backend/src/main/java/com/typeahead/service/BatchAggregationService.java#L71) — for each changed query it deletes prefixes of length 1..`MAX_PREFIX_LENGTH` ([:74](../backend/src/main/java/com/typeahead/service/BatchAggregationService.java#L74), constant [Constants.java:27](../backend/src/main/java/com/typeahead/configuration/Constants.java#L27)).
- **Why bound at length 6:** every changed query could in principle affect prefixes
  of every length, but typeahead lookups use *short* prefixes. Capping at 6 keeps
  the number of `DEL`s per flush bounded and predictable while covering the
  prefixes users actually type. The TTL backstops anything longer.

### 5.4 Buffer data structure: `ConcurrentHashMap<String, LongAdder>`

- **Where:** [SearchEventBuffer.java](../backend/src/main/java/com/typeahead/service/SearchEventBuffer.java) — eager per-query aggregation; `flushBufferedCounts` swap-drains.
- **Why:** counts accumulate per **distinct** query, so 1000 searches of one query
  cost a single map entry plus a counter — buffer memory is **O(distinct queries in
  the window), not O(submissions)**. That matters because search traffic is Zipfian
  (a few queries dominate), so the eager map collapses the hot ones immediately.
  `LongAdder` is purpose-built for many threads incrementing the same hot key with
  minimal contention. Draining atomically swaps in a fresh map and sums the old one.
- **search_events:** the flush writes one audit row **per distinct query** in the
  window. We stamp flush time (not real submit time), so per-submission rows would
  add no information a count map loses.
- **Alternative rejected:** a `ConcurrentLinkedQueue<String>` of raw submissions —
  simpler, but O(submissions) memory (1000 hot-query searches = 1000 entries) and
  more tail contention on a hot key. Its only edge was retaining raw events, which
  is moot since we stamp flush time anyway.

### 5.5 Upsert via `INSERT … ON CONFLICT DO UPDATE`

- **Where:** [QueryFrequencyRepository.java:21](../backend/src/main/java/com/typeahead/repository/QueryFrequencyRepository.java#L21).
- **Why:** a brand-new query and an existing one are handled in a single
  statement, atomically, with no read-modify-write race. `total_count = total_count
  + :count` is computed in the database, so concurrent flushes (or future multiple
  app instances) can't lose increments.
- **Alternatives rejected:**
  - *`SELECT` then `INSERT`/`UPDATE` in Java:* a classic check-then-act race and
    two round-trips per query.
  - *JPA `save()` on a managed entity:* requires loading the row first and risks
    lost updates under concurrency; the native upsert is both faster and safer.

---

### 5.6 Trending = decayed recent activity, blended into ranking

- **Where:** decay + refresh in [TrendingService](../backend/src/main/java/com/typeahead/service/TrendingService.java), scheduled by [TrendingRefreshScheduler](../backend/src/main/java/com/typeahead/scheduler/TrendingRefreshScheduler.java); decay query [repo](../backend/src/main/java/com/typeahead/repository/QueryFrequencyRepository.java#L40-L44); blended ranking constant [Constants](../backend/src/main/java/com/typeahead/configuration/Constants.java).
- **Recency signal:** `recent_count` accumulates on each batch flush, and a 60 s
  job multiplies it by `RECENCY_DECAY_FACTOR` (0.8, ≈3 min half-life). So a query
  that spiked then stopped fades automatically — this is what stops a once-viral
  query from trending forever.
- **Why decay (not a time-windowed bucket count):** decay is a single cheap
  `UPDATE … WHERE recent_count > 0` over a small partial-indexed set, with no extra
  tables or per-bucket bookkeeping. A sliding window of timestamped buckets is more
  precise but materially more code and storage; decay captures "recent + fading"
  well enough and is trivial to explain.
- **Why blend `total + recent × boost` for `/suggest`:** the assignment wants the
  *same* suggestion API to support improved ranking, not a separate path. The
  additive blend keeps all-time popularity as a baseline while letting recent
  activity promote a query; `?rank=count` exposes the basic ranking for comparison.
- **Cache on rerank — the honest trade-off:** decay reorders rankings globally,
  but we don't invalidate every prefix on every decay tick (that would be a
  cache-wide flush every 60 s). Instead: `trending:global` is recomputed each tick;
  per-prefix suggestion caches rely on the 5 min TTL plus write-time invalidation,
  so decay-driven reorderings converge within one TTL. We trade a little freshness
  for not stampeding the cache.

## 6. Cross-cutting decisions

### 6.1 Normalization (trim + lowercase) on both read and write

- **Where:** read [SuggestionService.java:54](../backend/src/main/java/com/typeahead/service/SuggestionService.java#L54); write [SearchSubmissionService.java:19](../backend/src/main/java/com/typeahead/service/SearchSubmissionService.java#L19).
- **Why:** the cache key, the SQL prefix scan, and the stored data must agree on
  case, otherwise `LIKE 'iph%'` misses `IPHONE` and the same prefix yields two
  cache keys. Normalizing once at the edges keeps a single canonical form and lets
  the prefix index stay case-sensitive (cheaper than a functional `lower()` index).
- **Coupling noted:** this assumes the seed data is lowercase. ORCAS queries are,
  so it holds; for mixed-case data we'd lowercase during ingest too (audit §8).

### 6.2 Centralized constants; no hardcoded Redis keys

- **Where:** [Constants.java](../backend/src/main/java/com/typeahead/configuration/Constants.java) — key prefix, TTL, max suggestions, max prefix length, and the `suggestionKey()` builder.
- **Why:** the Redis key format and cache policy appear in multiple places (read
  populate, invalidate). Centralizing them prevents drift (e.g. one site writing
  `suggest:` and another `suggestion:`) and makes policy changes one-line.

### 6.3 Graceful degradation: Redis failures never fail a request

- **Where:** every Redis call in [PrefixSuggestionCache.java](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java) is wrapped — read [:48](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java#L48), populate [:59](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java#L59), invalidate [:68](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java#L68) — logging and falling back rather than throwing.
- **Why:** the cache is an optimization, not a dependency. A dead node should
  degrade latency (fall back to Postgres), not return errors. This makes the cache
  layer fault-isolated by construction.
- **Alternatives rejected:** a dedicated `CacheNodeUnavailableException` (in the
  original spec) — dropped because the desired behavior is *silent fallback*, so a
  caught-and-logged exception is simpler than a custom type nobody handles.

### 6.4 Config binding & DI wiring

- **Where:** [RedisClusterConfiguration.java:19](../backend/src/main/java/com/typeahead/configuration/RedisClusterConfiguration.java#L19) binds `typeahead.redis.nodes`; beans for `RedisNodeClients` and `ConsistentHashRouter` at [:39-46](../backend/src/main/java/com/typeahead/configuration/RedisClusterConfiguration.java#L39-L46).
- **Why:** node topology is environment-specific (localhost vs Docker service
  names), so it belongs in config, not code. Building the ring and clients once as
  singletons means the ring is computed at startup, not per request.

---

## 7. Data ingestion (real data, isolated bootstrap)

- **Where:** [load_orcas.sh](../docker/dataset-loader/load_orcas.sh); schema prereq [01_schema.sql](../docker/postgres/initdb/01_schema.sql).
- **Decisions & why:**
  - *Real ORCAS data, top 1M by click count:* popularity ranking is only
    meaningful on real query distributions; click-count-per-query is a genuine
    popularity signal. `TOP_N` is configurable [load_orcas.sh:18](../docker/dataset-loader/load_orcas.sh#L18).
  - *Shell ETL (`zcat | cut | sort | uniq -c | sort -rn | head`), not a Java job:*
    aggregating an 18.8M-row / 3.6 GB file is a classic external-sort problem; GNU
    `sort` spills to disk and handles it in bounded memory, where an in-JVM
    `HashMap` of ~10M keys risks heap blowup. Counting pipeline at [:56-58](../docker/dataset-loader/load_orcas.sh#L56-L58).
  - *Bulk load via `\copy`* [load_orcas.sh:71](../docker/dataset-loader/load_orcas.sh#L71): orders of magnitude faster than row-by-row inserts for 1M rows.
  - *Idempotent + cached:* skips if already loaded [:26-28](../docker/dataset-loader/load_orcas.sh#L26-L28); reuses a cached download / `ORCAS_LOCAL_PATH` [:33-34](../docker/dataset-loader/load_orcas.sh#L33-L34); reuses the counts file so a retry doesn't re-sort.
  - *Two non-obvious correctness fixes are encoded here* (see comments at
    [:49-50](../docker/dataset-loader/load_orcas.sh#L49-L50) and [:63-67](../docker/dataset-loader/load_orcas.sh#L63-L67)): writing sorted counts to a file before `head` avoids a `SIGPIPE`
    abort under `pipefail`, and reformatting with `sed` (not `awk` field-rebuild)
    preserves internal whitespace so distinct queries don't collapse into
    duplicate-key collisions.
- **Alternatives rejected:** loading the full ~10M distinct queries (heavier, long
  tail rarely typed); synthetic data (the user explicitly required real data);
  doing the aggregation inside the Spring app (couples a one-time bootstrap to the
  serving app and risks OOM).

---

## 8. Orchestration, deployment & security

- **Startup ordering by health, not luck:** [docker-compose.yml](../docker/docker-compose.yml) — loader waits for Postgres `service_healthy` ([:72](../docker/docker-compose.yml#L72)); backend waits for Postgres + all 3 Redis healthy and for the loader's `service_completed_successfully` ([:93-101](../docker/docker-compose.yml#L93-L101)); frontend waits for backend. This guarantees the schema exists, data is loaded, and caches are reachable before the app serves.
- **Redis not published to the host** ([§ comment + omitted `ports`](../docker/docker-compose.yml#L27)): the backend reaches Redis over the internal network; exposing it invited cross-protocol HTTP probes (the "possible SECURITY ATTACK" Redis log). Removing the host mapping eliminates that surface.
- **Other ports bound to `127.0.0.1`** ([:14](../docker/docker-compose.yml#L14), [:90](../docker/docker-compose.yml#L90), [:112](../docker/docker-compose.yml#L112)): reachable from the dev machine, not the LAN.
- **Redis persistence disabled** ([:30](../docker/docker-compose.yml#L30)): it's a cache — RDB/AOF would be discarded overhead and add fork-induced latency blips.

---

## 9. System audit — correctness, limits, and honest caveats

What works well, and where the edges are. Severity is relative to an *educational
MVP*, not a production deployment.

**Sound by construction**

- *No lost increments:* DB-side additive upsert ([QueryFrequencyRepository.java:21](../backend/src/main/java/com/typeahead/repository/QueryFrequencyRepository.java#L21)) is safe under concurrent/overlapping flushes and even multiple app instances.
- *No cache stampede on topology change:* consistent hashing remaps ~1/N keys, not all.
- *Cache faults are non-fatal:* reads degrade to Postgres ([§6.3](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java#L48)).
- *Deterministic routing:* asserted by [ConsistentHashRouterTest](../backend/src/test/java/com/typeahead/hashing/ConsistentHashRouterTest.java).

**Known limitations / risks**

1. **Buffer is in-memory and non-durable** ([SearchEventBuffer.java](../backend/src/main/java/com/typeahead/service/SearchEventBuffer.java)).
   - *Durability:* a backend crash between flushes loses up to ~30 s of counts.
     Acceptable — counts are approximate popularity, Postgres stays consistent.
   - *Memory:* bounded by **distinct queries per window** (eager `LongAdder` count-map),
     not by submission volume, so a hot-query spike no longer blows it up. Still
     technically unbounded in the distinct-query dimension; a size-triggered flush
     would cap it if needed. **Low risk.**
2. **Swap-drain is not perfectly atomic with submission.** `flushBufferedCounts`
   swaps in a fresh map; an increment that read the old map reference and completes
   after the sum is, at worst, a single dropped increment — otherwise it lands in
   the next batch. **Benign** for approximate counts.
3. **Per-query upsert loop, not a single bulk statement.** The flush issues one
   upsert per distinct query ([BatchAggregationService](../backend/src/main/java/com/typeahead/service/BatchAggregationService.java#L47)). Fine for 30 s batches; under very high
   write diversity this is N statements/flush. *Future:* multi-row upsert. **Low.**
4. **Invalidation only covers prefixes up to length 6** ([:74](../backend/src/main/java/com/typeahead/service/BatchAggregationService.java#L74)). Longer prefixes can
   serve slightly stale results until the 5-min TTL expires. **Low**, by design.
5. **Case-sensitivity depends on lowercase data** ([§6.1](../backend/src/main/java/com/typeahead/service/SuggestionService.java#L54)). True for ORCAS; mixed-case
   ingest would silently miss matches. *Fix:* lowercase during load. **Low/data-
   dependent.**
6. **Trending freshness vs. cache** ([TrendingService](../backend/src/main/java/com/typeahead/service/TrendingService.java)). `recent_count` now decays
   (×0.8/min) and feeds recency ranking, but per-prefix suggestion caches are not
   invalidated on every decay tick — decay-driven reorderings converge within the
   5 min TTL rather than instantly. **Deliberate trade-off** (avoids a cache-wide
   flush each minute); see §5.6.
7. **"Distributed" is logical, not physical.** The three Redis nodes run as three
   containers on one host, demonstrating the routing/sharding mechanism — not
   real multi-machine fault tolerance. Genuine HA would place nodes on separate
   hosts and add per-shard replicas. **Expected for the exercise.**
8. **Naming caveat:** the config class is `RedisClusterConfiguration` (to match the
   spec's file list), but this is **not Redis Cluster** — it's app-level sharding
   over standalone nodes. The name is historical; the mechanism is §3.1.
9. **No auth / rate limiting / input-size caps on the API.** Acceptable for local
   dev; required before any exposure. **N/A locally, high if exposed.**
10. **Single-writer scheduler assumption.** `fixedDelay` prevents overlap within
    one instance; running multiple backend instances means multiple buffers and
    schedulers. Counts still aggregate correctly (additive upsert) and the cache
    is shared, but each instance flushes its own buffer. **Works, with caveats.**

**Performance vs targets**

- *Suggestion latency < 50 ms:* met on cache hit (one Redis `GET` + deserialize);
  on miss, a single indexed range scan + populate — well within budget at 1M rows.
- *Cache hit rate > 90%:* achievable because suggestion traffic is heavily skewed
  to popular prefixes and cache-aside caches exactly those; cold start and the
  post-flush invalidation of changed prefixes are the only systematic misses.
- *Batch interval 30 s / top-10 returned:* enforced in code ([scheduler](../backend/src/main/java/com/typeahead/scheduler/BatchWriteScheduler.java#L17), [Constants](../backend/src/main/java/com/typeahead/configuration/Constants.java#L21)).

---

## 10. Decision summary

| Area | Choice | Code | Chief alternative rejected |
|------|--------|------|----------------------------|
| Source of truth | Postgres; Redis = disposable cache | [PrefixSuggestionCache](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java) | Redis as primary store |
| Prefix search | `LIKE 'p%'` + `text_pattern_ops` index | [repo:14](../backend/src/main/java/com/typeahead/repository/QueryFrequencyRepository.java#L14), [schema:20](../docker/postgres/initdb/01_schema.sql#L20) | trigram / Elasticsearch / in-app trie |
| Cache distribution | client-side consistent hashing, 3 nodes | [HashRing](../backend/src/main/java/com/typeahead/hashing/HashRing.java), [router](../backend/src/main/java/com/typeahead/hashing/ConsistentHashRouter.java) | round-robin, modulo, Redis Cluster |
| Ring | TreeMap + 160 vnodes + MD5 | [HashRing:17,35,44](../backend/src/main/java/com/typeahead/hashing/HashRing.java#L17) | rendezvous hashing, `hashCode()` |
| Caching policy | cache-aside + TTL + targeted invalidation | [SuggestionService](../backend/src/main/java/com/typeahead/service/SuggestionService.java#L30), [Batch:71](../backend/src/main/java/com/typeahead/service/BatchAggregationService.java#L71) | read-through, full flush, no TTL |
| Redis client | Lettuce, 1 conn/node | [RedisCacheNodeClient](../backend/src/main/java/com/typeahead/cache/RedisCacheNodeClient.java) | RedisTemplate, Jedis, Redisson |
| Write path | RAM count-map (`ConcurrentHashMap`+`LongAdder`) + 30 s batch | [buffer](../backend/src/main/java/com/typeahead/service/SearchEventBuffer.java), [scheduler:17](../backend/src/main/java/com/typeahead/scheduler/BatchWriteScheduler.java#L17) | raw-submission queue, synchronous write, Kafka |
| Counting | additive `ON CONFLICT` upsert | [repo:21](../backend/src/main/java/com/typeahead/repository/QueryFrequencyRepository.java#L21) | select-then-update, JPA save |
| Schema | initdb SQL + `ddl-auto: validate` | [schema](../docker/postgres/initdb/01_schema.sql), [yml:12](../backend/src/main/resources/application.yml#L12) | Hibernate auto-DDL, Flyway |
| Ingestion | real ORCAS top-1M, shell external-sort ETL | [load_orcas.sh](../docker/dataset-loader/load_orcas.sh) | synthetic data, in-JVM aggregation |
| Exposure | Redis internal-only, others on 127.0.0.1, no persistence | [compose:27,30](../docker/docker-compose.yml#L27) | publishing Redis to host |
