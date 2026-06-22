package com.typeahead.scheduler;

import com.typeahead.service.TrendingService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Decays recent activity and refreshes the trending list every 60 seconds. */
@Component
public class TrendingRefreshScheduler {

    private final TrendingService trendingService;

    public TrendingRefreshScheduler(TrendingService trendingService) {
        this.trendingService = trendingService;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void refreshTrendingQueries() {
        trendingService.refreshTrendingQueries();
    }
}
