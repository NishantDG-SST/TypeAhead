package com.typeahead.service;

import com.typeahead.cache.PrefixSuggestionCache;
import com.typeahead.configuration.Constants;
import com.typeahead.model.SearchEvent;
import com.typeahead.repository.QueryFrequencyRepository;
import com.typeahead.repository.SearchEventRepository;
import com.typeahead.support.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Drains the search buffer and writes it to PostgreSQL in one batch: increments
 * query counts, records one audit row per distinct query, then invalidates the
 * affected prefix caches so the next read repopulates from fresh data.
 */
@Service
public class BatchAggregationService {

    private static final Logger log = LoggerFactory.getLogger(BatchAggregationService.class);

    private final SearchEventBuffer searchEventBuffer;
    private final QueryFrequencyRepository queryFrequencyRepository;
    private final SearchEventRepository searchEventRepository;
    private final PrefixSuggestionCache suggestionCache;
    private final Metrics metrics;

    public BatchAggregationService(SearchEventBuffer searchEventBuffer,
                                   QueryFrequencyRepository queryFrequencyRepository,
                                   SearchEventRepository searchEventRepository,
                                   PrefixSuggestionCache suggestionCache,
                                   Metrics metrics) {
        this.searchEventBuffer = searchEventBuffer;
        this.queryFrequencyRepository = queryFrequencyRepository;
        this.searchEventRepository = searchEventRepository;
        this.suggestionCache = suggestionCache;
        this.metrics = metrics;
    }

    @Transactional
    public void flushBufferedCounts() {
        Map<String, Long> countsByQuery = searchEventBuffer.flushBufferedCounts();
        if (countsByQuery.isEmpty()) {
            return;
        }
        long totalSubmissions = countsByQuery.values().stream().mapToLong(Long::longValue).sum();

        countsByQuery.forEach(queryFrequencyRepository::incrementSearchCount);
        persistSearchEvents(countsByQuery.keySet());
        invalidateAffectedPrefixes(countsByQuery.keySet());
        // Recent activity changed, so the trending list is now stale.
        suggestionCache.invalidateTrending();

        metrics.recordSubmissions(totalSubmissions);
        metrics.recordUpserts(countsByQuery.size());
        log.info("Flushed {} submissions across {} distinct queries", totalSubmissions, countsByQuery.size());
    }

    /** One audit row per distinct query searched in this window (stamped at flush time). */
    private void persistSearchEvents(Set<String> queries) {
        Instant now = Instant.now();
        List<SearchEvent> events = queries.stream()
                .map(query -> new SearchEvent(query, now))
                .toList();
        searchEventRepository.saveAll(events);
    }

    private void invalidateAffectedPrefixes(Set<String> queries) {
        Set<String> prefixes = new HashSet<>();
        for (String query : queries) {
            int maxLength = Math.min(query.length(), Constants.MAX_PREFIX_LENGTH);
            for (int length = 1; length <= maxLength; length++) {
                prefixes.add(query.substring(0, length));
            }
        }
        prefixes.forEach(suggestionCache::invalidatePrefix);
    }
}
