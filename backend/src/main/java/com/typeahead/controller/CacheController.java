package com.typeahead.controller;

import com.typeahead.cache.PrefixSuggestionCache;
import com.typeahead.dto.RankMode;
import com.typeahead.hashing.CacheNode;
import com.typeahead.support.Metrics;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/cache")
public class CacheController {

    private final PrefixSuggestionCache suggestionCache;
    private final Metrics metrics;

    public CacheController(PrefixSuggestionCache suggestionCache, Metrics metrics) {
        this.suggestionCache = suggestionCache;
        this.metrics = metrics;
    }

    /**
     * GET /cache/debug?prefix=<prefix>
     * Shows which cache node owns the prefix (via consistent hashing) and whether
     * its suggestion entry is currently cached (HIT) or not (MISS).
     */
    @GetMapping("/debug")
    public Map<String, Object> debug(@RequestParam("prefix") String prefix) {
        String normalized = prefix == null ? "" : prefix.trim().toLowerCase();
        CacheNode node = suggestionCache.nodeForPrefix(normalized);
        boolean cached = suggestionCache.isSuggestionCached(normalized, RankMode.RECENCY);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("prefix", prefix);
        response.put("normalizedPrefix", normalized);
        response.put("cacheNode", Map.of("id", node.id(), "host", node.host(), "port", node.port()));
        response.put("status", cached ? "HIT" : "MISS");
        return response;
    }

    /** GET /cache/stats -> cache hit rate and batch write-reduction counters. */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("cacheHits", metrics.cacheHits());
        response.put("cacheMisses", metrics.cacheMisses());
        response.put("cacheHitRate", metrics.cacheHitRate());
        response.put("bufferedSubmissions", metrics.bufferedSubmissions());
        response.put("databaseUpserts", metrics.databaseUpserts());
        response.put("writeReductionRatio", metrics.writeReductionRatio());
        return response;
    }
}
