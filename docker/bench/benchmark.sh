#!/usr/bin/env bash
# Performance benchmark: suggestion latency (p50/p95/p99), cache hit rate, and
# batch write reduction. Run with the stack up:  bash docker/bench/benchmark.sh
# Override the API base with API=http://host:port bash docker/bench/benchmark.sh
set -u
API="${API:-http://localhost:8080}"

echo "==================================================================="
echo " TypeAhead performance benchmark   ($API)"
echo "==================================================================="

echo
echo "### Latency — 500 suggestion requests over realistic prefixes"
python3 - "$API" <<'PY'
import sys, time, urllib.request, urllib.parse, random
api = sys.argv[1]
prefixes = ["a","ab","amazon","app","b","be","best","c","ca","cha","face","fb","g","go","goog",
            "h","how","how to","i","ip","iph","iphone","j","ja","java","n","ne","net","new",
            "s","sa","sea","t","th","the","w","we","wea","weather","y","yo","you","youtube"]
for p in prefixes:  # warm the cache so we measure steady state
    urllib.request.urlopen(f"{api}/suggest?q={urllib.parse.quote(p)}").read()
lat=[]; N=500
for _ in range(N):
    p=random.choice(prefixes)
    t=time.perf_counter()
    urllib.request.urlopen(f"{api}/suggest?q={urllib.parse.quote(p)}").read()
    lat.append((time.perf_counter()-t)*1000)
lat.sort()
pct=lambda q: lat[min(len(lat)-1,int(len(lat)*q))]
print(f"  requests={N}  min={lat[0]:.2f}  p50={pct(.5):.2f}  p95={pct(.95):.2f}  "
      f"p99={pct(.99):.2f}  max={lat[-1]:.2f}  mean={sum(lat)/len(lat):.2f}  (ms)")
PY

echo
echo "### Cache hit rate (cumulative)"
curl -s "$API/cache/stats" | python3 -c "import sys,json;d=json.load(sys.stdin);print(f'  hits={d[\"cacheHits\"]} misses={d[\"cacheMisses\"]} hitRate={d[\"cacheHitRate\"]*100:.1f}%')"

echo
echo "### Write reduction — 300 submissions across 5 distinct queries + one flush"
QUERIES=("iphone" "iphone 15" "best buy" "weather" "java tutorial")
for i in $(seq 1 300); do
  q="${QUERIES[$((RANDOM % ${#QUERIES[@]}))]}"
  curl -s -XPOST "$API/search" -H 'Content-Type: application/json' -d "{\"query\":\"$q\"}" >/dev/null &
  (( i % 50 == 0 )) && wait
done; wait
echo "  submitted 300 searches; waiting for the 30s batch flush..."
sleep 32
curl -s "$API/cache/stats" | python3 -c "
import sys,json; d=json.load(sys.stdin)
print(f'  bufferedSubmissions={d[\"bufferedSubmissions\"]} databaseUpserts={d[\"databaseUpserts\"]} '
      f'writeReduction={d[\"writeReductionRatio\"]:.1f}x')
"
