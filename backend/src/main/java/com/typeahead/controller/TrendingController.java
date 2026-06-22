package com.typeahead.controller;

import com.typeahead.dto.TrendingResponse;
import com.typeahead.service.TrendingService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TrendingController {

    private final TrendingService trendingService;

    public TrendingController(TrendingService trendingService) {
        this.trendingService = trendingService;
    }

    /** GET /trending -> queries with the most recent (decayed) activity. */
    @GetMapping("/trending")
    public TrendingResponse trending() {
        return trendingService.getTrendingQueries();
    }
}
