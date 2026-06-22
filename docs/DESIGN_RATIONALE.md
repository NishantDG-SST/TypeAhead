# DESIGN_RATIONALE.md

How this system is *derived from constraints*, not assembled from a parts list.
[ARCHITECTURE.md](ARCHITECTURE.md) records **what** we built and the alternatives
we weighed; this document walks the chain that makes each component *inevitable*:

```
Problem → Constraint → Bottleneck → Solution → New bottleneck → Next solution
```

Each step ends with **↳ In our build:** — an honest note on whether our code
reaches the ideal the derivation points at, falls short, or deliberately trades
it away. The honest gaps are collected at the end (§13).

---

## 1. Classify the problem before naming any tech

A user types `iph` and wants:

```
iphone
iphone 15
iphone charger
```

That is `prefix → top completions`. There is no join, no transaction, no
relational integrity requirement. It is a **lookup**, and it is overwhelmingly a
**read** problem — reads outnumber writes by orders of magnitude, and a read must
return in well under ~50 ms while a write can be late.

> **Consequence that governs everything downstream:** optimize the read path to
> the point of caching precomputed answers; treat the write path as background
> work that may lag.

**↳ In our build:** the two paths are split exactly on this seam — a hot cached
read path ([SuggestionService](../backend/src/main/java/com/typeahead/service/SuggestionService.java)) and a deferred batched write path ([SearchEventBuffer](../backend/src/main/java/com/typeahead/service/SearchEventBuffer.java) + [BatchWriteScheduler](../backend/src/main/java/com/typeahead/scheduler/BatchWriteScheduler.java)).

---

## 2. Single machine first: what data structure?

Forget distribution. With queries on one box, the naive answer is `LIKE 'iph%'`.
The textbook-better answer is a **trie**: lookup is `O(len(prefix))`, independent
of the number of queries — and shared prefixes (`iphone`, `iphone 15`) share
nodes.

But there's a subtlety most stop short of: a trie locates the prefix node fast,
yet you still need the **top-K completions under it ranked by popularity**.
Walking the whole subtree under `a` to rank millions of completions at request
time is the real cost. The strong design therefore stores **precomputed top-K at
each prefix** (trie node, or a `prefix → top-K` table), so a read is a pure
lookup with *no request-time ranking*.

**↳ In our build — this is our most deliberate divergence.** We do **not** keep a
trie. We:
- cache `prefix → top-10 JSON` in Redis (a precomputed-top-K *cache*, populated
  lazily), and
- on a cache miss, fall back to an indexed SQL prefix scan:
  `LIKE 'p%' ORDER BY total_count DESC LIMIT 10` over a `text_pattern_ops` B-tree
  ([repo](../backend/src/main/java/com/typeahead/repository/QueryFrequencyRepository.java#L14), [index](../docker/postgres/initdb/01_schema.sql#L18-L20)).

Why this is defensible: with that index, `LIKE 'p%'` is a **range scan**
(`O(log N + matches)`), not the `O(N)` table scan the naive critique assumes; and
the cache means we pay that cost ~once per prefix. **Where the critique still
bites:** a cold miss on a *broad* prefix (`a`, `s`) must scan **and sort** a huge
match set in Postgres — exactly the request-time ranking a trie-with-top-K
avoids. We traded the trie for SQL+cache simplicity (see §13 for the fix:
*precompute top-K during the batch and push it into the cache*).

---

## 3. Now scale the data: does one machine hold it?

Estimate: ~100M unique queries × ~15 chars ⇒ up to ~1.5B trie nodes. One box's
RAM won't hold it, and one box caps throughput. **Distribution is forced by the
data size — we arrive at it before naming Redis.**

**↳ In our build:** we shard the cache keyspace across **3 nodes**. (Honest scope:
3 *containers on one host* — this proves the sharding mechanism, not physical
multi-machine capacity; see §13.)

---

## 4. How do we split the keyspace without hotspots?

Range-sharding (`A–F`, `G–M`, …) is the obvious split and the obvious mistake:
the letter `s` might carry 40% of traffic, so one shard melts. We need a split
that **scatters** keys evenly and **moves few keys when membership changes** —
that is **consistent hashing**. It appears not because it's fashionable, but as
the answer to "range sharding creates hotspots and resharding is catastrophic."

**↳ In our build:** a hash ring with **virtual nodes** for even spread
([HashRing](../backend/src/main/java/com/typeahead/hashing/HashRing.java#L17)) and deterministic routing ([ConsistentHashRouter](../backend/src/main/java/com/typeahead/hashing/ConsistentHashRouter.java#L15)). **Critical caveat:** this balances *which keys live where*; it does **not**
balance *load per key*. A single hot prefix still maps to a single node — see §11.

---

## 5. Where does the cache live? RAM, therefore Redis

Latency dictates the medium: disk seeks are milliseconds, RAM is nanoseconds, and
autocomplete is latency-bound. The cache must be **in memory**. We also just
decided it must be **distributed**. "In-memory + distributed + key→value" *is the
definition of Redis* — so Redis is selected by its properties, not its
popularity.

**↳ In our build:** [Lettuce](../backend/src/main/java/com/typeahead/cache/RedisCacheNodeClient.java), one connection per shard, and because it's purely a cache we **turn persistence off** ([compose](../docker/docker-compose.yml#L30)) — RDB/AOF would be discarded overhead.

---

## 6. Redis can vanish — we need a source of truth → a database

If Redis is everything and it crashes, the dataset is gone. So a **durable source
of truth** is required, and *that* is why a database appears — `need persistence →
database`, not `everyone uses Postgres`.

**↳ In our build:** Postgres is authoritative; Redis is disposable and rebuilds
from it via cache-aside ([PrefixSuggestionCache](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java)). Lose all Redis nodes ⇒ slower, not broken.

---

## 7. What does the database actually store?

Not prefixes, not cached lists — the **canonical facts**: each query, its count,
and time. Everything else (cache entries, trie, top-K lists) is *derived* and
rebuildable from this.

**↳ In our build:** `query_frequency(query_text, total_count, recent_count,
updated_at)` + a raw `search_events` log ([schema](../docker/postgres/initdb/01_schema.sql)). The cache is derived; the table is the truth.

---

## 8. How often should writes propagate? → write amplification → batching

One `iphone` search touches prefixes `i, ip, iph, ipho, iphon, iphone` — 6
updates. At 200k searches/s that's **1.2M cache writes/s** if done eagerly.
Possible, wasteful. The fix is to **accumulate increments and flush periodically**
— batching emerges from write-amplification math, not preference.

**↳ In our build:** flush every 30 s ([scheduler](../backend/src/main/java/com/typeahead/scheduler/BatchWriteScheduler.java#L17)), collapsing many submissions into one additive upsert per distinct query ([upsert](../backend/src/main/java/com/typeahead/repository/QueryFrequencyRepository.java#L21)). We go one step further than the derivation: on write we **don't rewrite prefix
entries at all** — we *invalidate* the affected prefixes ([invalidate](../backend/src/main/java/com/typeahead/service/BatchAggregationService.java#L71)) and let reads repopulate lazily. Write amplification to Redis becomes a few `DEL`s, not
6 writes per search.

---

## 9. Why a queue/buffer? → decouple user latency from processing

When a user submits `iphone16`, must they wait for DB write + cache update +
analytics + trending recompute? No — they only care that the search ran. So:
**accept, record the event, return immediately**; process later. That is precisely
what a queue/buffer is for — decoupling request latency from downstream work.

**↳ In our build:** an in-memory [SearchEventBuffer](../backend/src/main/java/com/typeahead/service/SearchEventBuffer.java) — a `ConcurrentHashMap<String, LongAdder>` that aggregates per distinct query (O(distinct), not O(submissions)); submit is O(1) and returns instantly. **Honest gap:** it's an in-process map, **not** a durable broker (Kafka) — a
crash loses up to ~30 s of un-flushed counts. Acceptable because counts are
approximate popularity; called out in §13.

---

## 10. Trending is not `ORDER BY count DESC`

`covid` had ~1B searches in 2020 and ~0 in 2026, yet its lifetime count would
dominate forever. Raw count measures *fame*, not *trending*. Trending needs
**recency + frequency**, which leads naturally to **time-decay / EMA** scoring.

**↳ In our build — implemented.** `recent_count` accumulates from searches and is
**decayed ×0.8 each minute** ([TrendingService](../backend/src/main/java/com/typeahead/service/TrendingService.java) + [TrendingRefreshScheduler](../backend/src/main/java/com/typeahead/scheduler/TrendingRefreshScheduler.java)), so a query that
spiked then went quiet loses its position within minutes. `/suggest` ranks by the
blend `total_count + recent_count × boost` (the *same* API, switchable via
`?rank=`), and `/trending` lists the top decayed-recent queries. Demonstrated in
[PERFORMANCE.md §4](PERFORMANCE.md).

---

## 11. The real bottleneck is hot prefixes — not the database

People guess "the database." But a read-heavy, cached system's pain is **hot
prefixes**: `a`, `s`, `t` draw millions of requests for the *same* keys. Sharding
the keyspace doesn't help here — consistent hashing pins each hot prefix to **one
node**, which then becomes the hotspot. The fixes are **replication of hot keys /
multiple cache copies / load-balanced read replicas / client-edge caching**.

**↳ In our build — this is an unaddressed gap, and the most important one.** Our
consistent hashing distributes *distinct* prefixes across 3 nodes, but a single
viral prefix still lands on a single node with a single connection. We have **no
hot-key replication, no read replicas, no per-prefix load spreading.** For a local
MVP at low QPS it's invisible; at real scale it's the first thing that would fall
over. (Listed in [ARCHITECTURE.md §9](ARCHITECTURE.md#9-system-audit--correctness-limits-and-honest-caveats) too.)

---

## 12. Node failure — the *actual* point of consistent hashing

If `redis-node-2` dies, do we lose the system? No: only the keys it owned (~1/N)
become cold misses and get reassigned to the next node on the ring; everything
else stays hot. That graceful-degradation-and-rebalance property — not "even
distribution" alone — is *why* consistent hashing earns its place.

**↳ In our build:** the ring gives this remap-1/N behavior, and cache misses fall
through to Postgres so a dead node degrades latency, not correctness
([fallback](../backend/src/main/java/com/typeahead/cache/PrefixSuggestionCache.java#L48)). **Caveat:** membership is **static** (nodes come from config at startup);
we don't dynamically add/remove/rebalance nodes at runtime.

---

## The chain, at a glance

| # | Constraint / bottleneck | Component it forces | Status in our build |
|---|--------------------------|----------------------|----------------------|
| 1 | It's a read/lookup problem | cache-first read path | ✅ built |
| 2 | Fast single-box prefix lookup | trie / precomputed top-K | ⚠️ replaced with `LIKE`+index, cached top-K |
| 3 | Data exceeds one machine | distribution | ✅ (logical, 3 containers) |
| 4 | Range-shard hotspots | consistent hashing | ✅ built |
| 5 | Latency | in-memory store → Redis | ✅ built |
| 6 | Cache can crash | durable source of truth → Postgres | ✅ built |
| 7 | Derivable vs canonical data | store query/count/time | ✅ built |
| 8 | Write amplification | batching | ✅ built (+ invalidate-not-rewrite) |
| 9 | User latency vs processing | queue/buffer | ⚠️ in-memory, not durable |
| 10 | Stale fame ≠ trending | time-decay / EMA | ✅ built (×0.8/min decay + blend) |
| 11 | Hot prefixes | replication / multiple copies / LB | ❌ not addressed |
| 12 | Node failure | consistent-hash rebalancing | ✅ remap-1/N; static membership |

---

## 13. Honest divergences from the textbook derivation

1. **No trie; cached top-K + indexed `LIKE` instead.** Defensible (indexed range
   scan + cache), but a **cold miss on a broad prefix sorts a large set in
   Postgres**. *The clean fix that matches the derivation:* have the batch job
   **precompute top-K for each affected prefix and push it into Redis** during the
   flush, turning every read into a pure lookup and removing request-time ranking
   entirely. We chose lazy cache-aside for MVP simplicity.
2. **Hot prefixes are not handled** (§11). Consistent hashing balances the
   keyspace, not per-key load; a viral prefix is a single-node hotspot. Real fix:
   replicate hot keys across nodes and/or front them with read replicas/edge cache.
3. **Trending freshness vs. cache** (§10). Decay + recency ranking are implemented,
   but per-prefix suggestion caches converge to a new decayed order over the 5 min
   TTL rather than being invalidated on every 60 s decay tick — a deliberate
   trade-off to avoid a cache-wide flush each minute.
4. **The buffer is in-memory, not a durable broker** (§9). Up to ~30 s of counts
   are lost on a crash. The derivation's "queue" ideally implies Kafka-class
   durability; we accepted volatility because counts are approximate.
5. **Distribution is logical, not physical** (§3). Three containers on one host
   demonstrate routing; they don't provide multi-machine capacity or HA.
6. **Static cluster membership** (§12). Great failure *semantics*, but no runtime
   add/remove/auto-rebalance.

The point of listing these is the same as the point of the derivation: a design
is only as honest as its account of where it stops. Each gap above is a known
"next bottleneck → next solution" step, deliberately left at the MVP boundary.
