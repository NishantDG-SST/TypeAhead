package com.typeahead.repository;

import com.typeahead.model.QueryFrequency;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface QueryFrequencyRepository extends JpaRepository<QueryFrequency, Long> {

    /** Basic ranking: top suggestions for a prefix by all-time count (LIKE 'prefix%' ORDER BY total_count DESC LIMIT 10). */
    List<QueryFrequency> findTop10ByQueryTextStartingWithOrderByTotalCountDesc(String prefix);

    /** Enhanced ranking: blend all-time popularity with (decayed) recent activity. */
    @Query(value = """
            SELECT * FROM query_frequency
            WHERE query_text LIKE :prefix || '%'
            ORDER BY (total_count + recent_count * :boost) DESC
            LIMIT 10
            """, nativeQuery = true)
    List<QueryFrequency> findTop10ByPrefixRankedByRecency(@Param("prefix") String prefix, @Param("boost") long boost);

    /** Trending: the queries with the most recent (decayed) activity. */
    List<QueryFrequency> findTop10ByRecentCountGreaterThanOrderByRecentCountDesc(long threshold);

    /** Increment counts for a query, inserting the row if it does not exist yet. */
    @Modifying
    @Query(value = """
            INSERT INTO query_frequency (query_text, total_count, recent_count, updated_at)
            VALUES (:queryText, :count, :count, now())
            ON CONFLICT (query_text) DO UPDATE
                SET total_count = query_frequency.total_count + :count,
                    recent_count = query_frequency.recent_count + :count,
                    updated_at = now()
            """, nativeQuery = true)
    void incrementSearchCount(@Param("queryText") String queryText, @Param("count") long count);

    /** Decay every active query's recent_count so short-lived spikes fade over time. */
    @Modifying
    @Query(value = "UPDATE query_frequency SET recent_count = FLOOR(recent_count * :factor) WHERE recent_count > 0",
            nativeQuery = true)
    int decayRecentCounts(@Param("factor") double factor);
}
