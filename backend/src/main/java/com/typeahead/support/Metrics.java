package com.typeahead.support;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight runtime counters for the performance report: cache hit rate and
 * batch write-reduction. Exposed via GET /cache/stats.
 */
@Component
public class Metrics {

    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong cacheMisses = new AtomicLong();
    private final AtomicLong bufferedSubmissions = new AtomicLong();
    private final AtomicLong databaseUpserts = new AtomicLong();

    public void recordCacheHit() {
        cacheHits.incrementAndGet();
    }

    public void recordCacheMiss() {
        cacheMisses.incrementAndGet();
    }

    public void recordSubmissions(long count) {
        bufferedSubmissions.addAndGet(count);
    }

    public void recordUpserts(long count) {
        databaseUpserts.addAndGet(count);
    }

    public long cacheHits() {
        return cacheHits.get();
    }

    public long cacheMisses() {
        return cacheMisses.get();
    }

    public long bufferedSubmissions() {
        return bufferedSubmissions.get();
    }

    public long databaseUpserts() {
        return databaseUpserts.get();
    }

    public double cacheHitRate() {
        long total = cacheHits.get() + cacheMisses.get();
        return total == 0 ? 0.0 : (double) cacheHits.get() / total;
    }

    /** How many buffered submissions each DB upsert represents (higher = more batching benefit). */
    public double writeReductionRatio() {
        long upserts = databaseUpserts.get();
        return upserts == 0 ? 0.0 : (double) bufferedSubmissions.get() / upserts;
    }
}
