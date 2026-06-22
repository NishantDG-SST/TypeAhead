# PERFORMANCE.md

Measured performance of the TypeAhead backend against the assignment's
non-functional targets (§10). Numbers below were produced by
[`docker/bench/benchmark.sh`](../docker/bench/benchmark.sh) on the running stack
(real ORCAS dataset, 1,000,000 queries loaded; 3 standalone Redis nodes; single
backend container on a laptop).

> Reproduce: `bash docker/bench/benchmark.sh` with the stack up.

## 1. Suggestion latency

500 `GET /suggest` requests over 44 realistic prefixes (`a`, `iph`, `how to`,
`weather`, …) after a one-pass cache warm:

| Metric | Latency |
|--------|---------|
| min    | 1.58 ms |
| p50    | 2.73 ms |
| **p95** | **6.54 ms** |
| p99    | 13.67 ms |
| max    | 42.95 ms |
| mean   | 3.34 ms |

**Target: < 50 ms.** p95 is **6.5 ms** — ~7× under budget. The tail (p99/max)
comes from occasional cache misses that fall through to the indexed Postgres
prefix scan; even those stay within the 50 ms target.

## 2. Cache hit rate

From `GET /cache/stats` after the latency run:

| | |
|---|---|
| cache hits | 500 |
| cache misses | 46 |
| **hit rate** | **91.6 %** |

**Target: > 90 %.** Met. Each miss is exactly one Postgres read (the cache-aside
fallback), so **DB reads for suggestions = cache misses**.

> This is a **steady-state** figure (cache warmed, popular prefixes repeated — the
> real production pattern). The live `/cache/stats` counter is cumulative and
> traffic-dependent: under cold or exploratory browsing (typing many *distinct*
> prefixes once) it reads much lower, because every prefix's first touch is a miss
> by design. It climbs back above 90 % as popular prefixes repeat — e.g. a quick
> warm-and-repeat burst took a live counter from 36 % to ~88 % and rising.

## 3. Batch write reduction

300 `POST /search` submissions across 5 distinct queries, then one 30 s flush
cycle, read from `GET /cache/stats` (cumulative):

| | |
|---|---|
| buffered submissions | 302 |
| DB upserts written | 7 |
| **write reduction** | **43× fewer DB writes** |

Because submissions are aggregated by query before the flush, 302 individual
searches collapsed into 7 `INSERT … ON CONFLICT` statements. In a single isolated
flush of N submissions over K distinct queries the reduction is N/K (here ~300/5
= **60× per flush**); the cumulative figure (43×) includes earlier one-off test
queries. At realistic traffic with heavily repeated popular queries the ratio
grows further — this is the entire point of the buffer + scheduler.

**DB writes** = upserts (`query_frequency`) + one `search_events` audit row **per
distinct query** in the window, both issued only on the 30 s tick, never on the
request path. The buffer aggregates eagerly (a `ConcurrentHashMap<String,
LongAdder>`), so repeated hot queries collapse to one map entry before the flush.

## 4. Basic vs. recency-aware ranking (§7)

Same prefix `weath`, same API, two `rank` modes, before/after a recency spike of
60 searches for **"weather radar"**:

**Before** — identical ordering (all-time count):

```
rank=count        rank=recency
1. weather (2177)   1. weather (2177)
2. weather forecast 2. weather forecast
3. weather channel  3. weather channel
4. weather.com      4. weather.com
5. weather radar    5. weather radar
```

**After** 60 recent searches of "weather radar":

```
rank=count (basic)            rank=recency (enhanced)
1. weather (2177)             1. weather (2177)
2. weather forecast (1239)    2. weather radar (647)   ← jumped from #5 to #2
3. weather channel (1182)     3. weather forecast (1239)
4. weather.com (926)          4. weather channel (1182)
5. weather radar (647)        5. weather.com (926)
```

In **count** mode "weather radar" stays #5 (its all-time count is still mid-pack).
In **recency** mode the recent spike lifts it to #2, overtaking three queries with
~2× its all-time count. The score is `total_count + recent_count × RECENCY_BOOST`
(boost = 100), and `recent_count` is **decayed ×0.8 each minute**, so if the spike
stops, "weather radar" falls back down within minutes — it can't trend forever.

## How each number is obtained

- **Latency:** client-side wall-clock around each `GET /suggest` (Python).
- **Hit rate / DB reads:** `Metrics` counts every cache hit/miss in
  `PrefixSuggestionCache`; misses == suggestion DB reads. Exposed at `/cache/stats`.
- **Write reduction:** `Metrics` counts buffered submissions vs. DB upserts in
  `BatchAggregationService`; ratio at `/cache/stats`.
- **Consistent-hashing distribution:** see `GET /cache/debug?prefix=` and the
  unit test `ConsistentHashRouterTest` (asserts even spread + deterministic
  routing across the 3 nodes).
