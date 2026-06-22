package com.typeahead.configuration;

import com.typeahead.dto.RankMode;

import java.time.Duration;

/**
 * Centralized constants. Redis keys, cache policy, and ranking weights live here
 * only — never hardcode them elsewhere.
 */
public final class Constants {

    private Constants() {
    }

    /** Redis key prefix for cached suggestions, e.g. "suggest:rec:iph". */
    public static final String SUGGEST_KEY_PREFIX = "suggest:";

    /** Redis key holding the global trending list. */
    public static final String TRENDING_KEY = "trending:global";

    /** How long a populated suggestion entry stays cached. */
    public static final Duration SUGGESTION_TTL = Duration.ofMinutes(5);

    /** Trending changes faster than suggestions, so it expires sooner. */
    public static final Duration TRENDING_TTL = Duration.ofMinutes(1);

    /** Max number of suggestions / trending entries returned. */
    public static final int MAX_SUGGESTIONS = 10;

    /**
     * Longest prefix we invalidate after a batch write. Typeahead lookups use
     * short prefixes, so invalidating prefixes of length 1..MAX keeps work bounded.
     */
    public static final int MAX_PREFIX_LENGTH = 6;

    /**
     * Recency-aware ranking score = total_count + recent_count * RECENCY_BOOST.
     * A query needs ~RECENCY_BOOST recent searches to outrank one all-time count.
     */
    public static final long RECENCY_BOOST = 100;

    /**
     * Applied to recent_count on every trending refresh so short-lived spikes fade
     * (half-life ≈ 3 minutes at 0.8 per minute). This is the decay that prevents a
     * once-popular query from trending forever.
     */
    public static final double RECENCY_DECAY_FACTOR = 0.8;

    public static String suggestionKey(RankMode mode, String prefix) {
        return SUGGEST_KEY_PREFIX + mode.code() + ":" + prefix;
    }
}
