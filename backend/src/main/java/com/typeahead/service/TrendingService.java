package com.typeahead.service;

import com.typeahead.cache.PrefixSuggestionCache;
import com.typeahead.configuration.Constants;
import com.typeahead.dto.Suggestion;
import com.typeahead.dto.TrendingResponse;
import com.typeahead.model.QueryFrequency;
import com.typeahead.repository.QueryFrequencyRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Trending = queries with the most RECENT activity. recent_count accumulates from
 * searches and is decayed periodically (see {@link #refreshTrendingQueries()}), so
 * a query that spiked then went quiet loses its trending position over time.
 */
@Service
public class TrendingService {

    private final PrefixSuggestionCache suggestionCache;
    private final QueryFrequencyRepository queryFrequencyRepository;

    public TrendingService(PrefixSuggestionCache suggestionCache,
                           QueryFrequencyRepository queryFrequencyRepository) {
        this.suggestionCache = suggestionCache;
        this.queryFrequencyRepository = queryFrequencyRepository;
    }

    /** Cache-aside read of the global trending list. */
    public TrendingResponse getTrendingQueries() {
        List<Suggestion> trending = suggestionCache.getTrending().orElseGet(() -> {
            List<Suggestion> fresh = loadTrending();
            suggestionCache.populateTrending(fresh);
            return fresh;
        });
        return new TrendingResponse(trending);
    }

    /**
     * Periodic refresh: decay every active query's recent_count (so old spikes
     * fade), then recompute and repopulate the trending cache from fresh data.
     */
    @Transactional
    public void refreshTrendingQueries() {
        queryFrequencyRepository.decayRecentCounts(Constants.RECENCY_DECAY_FACTOR);
        suggestionCache.populateTrending(loadTrending());
    }

    private List<Suggestion> loadTrending() {
        return queryFrequencyRepository
                .findTop10ByRecentCountGreaterThanOrderByRecentCountDesc(0)
                .stream()
                .map(row -> new Suggestion(row.getQueryText(), row.getRecentCount()))
                .toList();
    }
}
