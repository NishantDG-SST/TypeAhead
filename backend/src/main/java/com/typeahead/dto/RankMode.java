package com.typeahead.dto;

/**
 * Ranking strategy for suggestions.
 * POPULARITY = sort by all-time count (basic). RECENCY = recency-aware blend (enhanced).
 */
public enum RankMode {
    POPULARITY("pop"),
    RECENCY("rec");

    private final String code;

    RankMode(String code) {
        this.code = code;
    }

    /** Short token used in the Redis key so the two rankings cache separately. */
    public String code() {
        return code;
    }

    /** Maps the ?rank= query param to a mode; defaults to the enhanced RECENCY ranking. */
    public static RankMode fromParam(String value) {
        if (value == null) {
            return RECENCY;
        }
        return switch (value.trim().toLowerCase()) {
            case "count", "popularity", "pop", "basic" -> POPULARITY;
            default -> RECENCY;
        };
    }
}
