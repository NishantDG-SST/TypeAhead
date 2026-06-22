# API.md

Base URL: `http://localhost:8080` (or via the frontend proxy on
`http://localhost:3000`, same paths). All responses are JSON.

---

## GET /suggest

Typeahead suggestions for a prefix.

| Param | Required | Default | Description |
|-------|----------|---------|-------------|
| `q`   | yes      | `""`    | The prefix being typed. |
| `rank`| no       | `recency` | `recency` = recency-aware (enhanced) ranking; `count` = all-time popularity (basic). |

- Returns **at most 10** suggestions, each starting with `q`.
- Input is trimmed and lowercased; empty/whitespace `q` returns an empty list.
- Mixed case and no-match prefixes are handled gracefully (empty list, HTTP 200).

```bash
curl 'http://localhost:8080/suggest?q=iph'
curl 'http://localhost:8080/suggest?q=iph&rank=count'
```

```json
{
  "prefix": "iph",
  "suggestions": [
    { "text": "iphone", "count": 63 },
    { "text": "iphone x price", "count": 29 }
  ]
}
```

`count` is the all-time `total_count`. Ordering differs by `rank`:
`recency` sorts by `total_count + recent_count × 100`, `count` by `total_count`.

---

## POST /search

Submit a search. The query is buffered in memory and persisted on the next batch
flush (≤ 30 s); the response returns immediately.

Request body:
```json
{ "query": "iphone 15" }
```

Response:
```json
{ "message": "Searched" }
```

- New query → inserted with the batched count; existing query → count incremented.
- `query` is required and non-blank (HTTP 400 otherwise).

```bash
curl -XPOST http://localhost:8080/search -H 'Content-Type: application/json' -d '{"query":"iphone 15"}'
```

---

## GET /trending

Queries with the most recent (decayed) activity. `count` here is the recent
activity score, not all-time count.

```bash
curl http://localhost:8080/trending
```

```json
{
  "trending": [
    { "text": "weather radar", "count": 60 },
    { "text": "iphone", "count": 12 }
  ]
}
```

`recent_count` is decayed ×0.8 each minute, so entries fade unless re-searched.

---

## GET /cache/debug

Shows which cache node owns a prefix (via consistent hashing) and whether its
suggestion entry is currently cached.

| Param | Required | Description |
|-------|----------|-------------|
| `prefix` | yes | The prefix to inspect. |

```bash
curl 'http://localhost:8080/cache/debug?prefix=iph'
```

```json
{
  "prefix": "iph",
  "normalizedPrefix": "iph",
  "cacheNode": { "id": "node-2", "host": "redis-node-2", "port": 6379 },
  "status": "HIT"
}
```

`status` is `HIT` if the recency-mode suggestion key exists on that node, else `MISS`.

---

## GET /cache/stats

Runtime metrics for the performance report.

```bash
curl http://localhost:8080/cache/stats
```

```json
{
  "cacheHits": 500,
  "cacheMisses": 46,
  "cacheHitRate": 0.916,
  "bufferedSubmissions": 302,
  "databaseUpserts": 7,
  "writeReductionRatio": 43.1
}
```

`cacheMisses` equals the number of suggestion reads that fell through to
PostgreSQL. `writeReductionRatio` = submissions ÷ DB upserts.

---

## GET /actuator/health

Spring Boot health check.

```json
{ "status": "UP" }
```
