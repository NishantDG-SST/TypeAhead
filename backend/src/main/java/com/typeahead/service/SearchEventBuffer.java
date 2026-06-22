package com.typeahead.service;

import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * In-memory aggregator of submitted search queries. Counts accumulate per
 * DISTINCT query — one map entry plus a counter — so 1000 searches of the same
 * query cost a single entry, not 1000. Drained by the batch writer on a schedule,
 * so no write touches PostgreSQL on the request path.
 *
 * LongAdder is used (not a plain counter) because it is built for many threads
 * incrementing the same hot key with minimal contention.
 */
@Component
public class SearchEventBuffer {

    // volatile so the flush's swap is promptly visible to producer threads.
    private volatile ConcurrentHashMap<String, LongAdder> counts = new ConcurrentHashMap<>();

    public void incrementSearchCount(String queryText) {
        counts.computeIfAbsent(queryText, key -> new LongAdder()).increment();
    }

    /**
     * Atomically swaps in a fresh map and returns the aggregated counts of the old
     * one: {query -> times searched since the last flush}. Counts are approximate
     * popularity, so an increment that races the swap is simply counted in the next
     * batch rather than being a correctness problem.
     */
    public Map<String, Long> flushBufferedCounts() {
        ConcurrentHashMap<String, LongAdder> drained = counts;
        counts = new ConcurrentHashMap<>();
        Map<String, Long> aggregated = new HashMap<>(drained.size());
        drained.forEach((query, adder) -> aggregated.put(query, adder.sum()));
        return aggregated;
    }
}
