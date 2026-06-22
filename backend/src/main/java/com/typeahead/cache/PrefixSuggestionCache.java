package com.typeahead.cache;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.typeahead.configuration.Constants;
import com.typeahead.dto.RankMode;
import com.typeahead.dto.Suggestion;
import com.typeahead.hashing.CacheNode;
import com.typeahead.hashing.ConsistentHashRouter;
import com.typeahead.support.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Cache-aside access to suggestion and trending lists in Redis. Keys are routed
 * to their owning node via consistent hashing. Any Redis failure is swallowed so
 * the read path degrades to PostgreSQL instead of failing.
 *
 * Routing key vs storage key: suggestions route by the bare prefix (so the same
 * prefix always lands on the same node regardless of ranking mode) but are stored
 * under a mode-qualified key so the two rankings cache independently.
 */
@Component
public class PrefixSuggestionCache {

    private static final Logger log = LoggerFactory.getLogger(PrefixSuggestionCache.class);
    private static final TypeReference<List<Suggestion>> SUGGESTION_LIST = new TypeReference<>() {
    };

    private final ConsistentHashRouter router;
    private final RedisNodeClients nodeClients;
    private final ObjectMapper objectMapper;
    private final Metrics metrics;

    public PrefixSuggestionCache(ConsistentHashRouter router,
                                 RedisNodeClients nodeClients,
                                 ObjectMapper objectMapper,
                                 Metrics metrics) {
        this.router = router;
        this.nodeClients = nodeClients;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
    }

    // ---- Suggestions (mode-aware) ----

    public Optional<List<Suggestion>> getSuggestions(String prefix, RankMode mode) {
        Optional<List<Suggestion>> value = read(prefix, Constants.suggestionKey(mode, prefix));
        if (value.isPresent()) {
            metrics.recordCacheHit();
        } else {
            metrics.recordCacheMiss();
        }
        return value;
    }

    public void populateSuggestions(String prefix, RankMode mode, List<Suggestion> suggestions) {
        write(prefix, Constants.suggestionKey(mode, prefix), suggestions, Constants.SUGGESTION_TTL);
    }

    /** A query change affects both rankings, so invalidate both mode keys for the prefix. */
    public void invalidatePrefix(String prefix) {
        remove(prefix, Constants.suggestionKey(RankMode.POPULARITY, prefix));
        remove(prefix, Constants.suggestionKey(RankMode.RECENCY, prefix));
    }

    // ---- Trending (single global key) ----

    public Optional<List<Suggestion>> getTrending() {
        return read(Constants.TRENDING_KEY, Constants.TRENDING_KEY);
    }

    public void populateTrending(List<Suggestion> trending) {
        write(Constants.TRENDING_KEY, Constants.TRENDING_KEY, trending, Constants.TRENDING_TTL);
    }

    public void invalidateTrending() {
        remove(Constants.TRENDING_KEY, Constants.TRENDING_KEY);
    }

    // ---- Debug helpers (GET /cache/debug) ----

    public CacheNode nodeForPrefix(String prefix) {
        return router.routePrefixToCacheNode(prefix);
    }

    public boolean isSuggestionCached(String prefix, RankMode mode) {
        try {
            return clientForRouting(prefix).exists(Constants.suggestionKey(mode, prefix));
        } catch (Exception e) {
            return false;
        }
    }

    // ---- internals ----

    private Optional<List<Suggestion>> read(String routingKey, String storageKey) {
        try {
            String value = clientForRouting(routingKey).get(storageKey);
            if (value == null) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(value, SUGGESTION_LIST));
        } catch (Exception e) {
            log.warn("Cache read failed for '{}', falling back to DB: {}", storageKey, e.getMessage());
            return Optional.empty();
        }
    }

    private void write(String routingKey, String storageKey, List<Suggestion> suggestions, Duration ttl) {
        try {
            clientForRouting(routingKey).setWithTtl(storageKey, objectMapper.writeValueAsString(suggestions), ttl);
        } catch (Exception e) {
            log.warn("Cache populate failed for '{}': {}", storageKey, e.getMessage());
        }
    }

    private void remove(String routingKey, String storageKey) {
        try {
            clientForRouting(routingKey).delete(storageKey);
        } catch (Exception e) {
            log.warn("Cache invalidate failed for '{}': {}", storageKey, e.getMessage());
        }
    }

    private RedisCacheNodeClient clientForRouting(String routingKey) {
        CacheNode node = router.routePrefixToCacheNode(routingKey);
        return nodeClients.clientFor(node);
    }
}
