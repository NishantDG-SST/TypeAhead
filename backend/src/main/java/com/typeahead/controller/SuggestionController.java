package com.typeahead.controller;

import com.typeahead.dto.RankMode;
import com.typeahead.dto.SuggestionResponse;
import com.typeahead.service.SuggestionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SuggestionController {

    private final SuggestionService suggestionService;

    public SuggestionController(SuggestionService suggestionService) {
        this.suggestionService = suggestionService;
    }

    /**
     * GET /suggest?q=<prefix>&rank=<count|recency>
     * rank defaults to the enhanced recency-aware ranking; rank=count gives the basic ranking.
     */
    @GetMapping("/suggest")
    public SuggestionResponse suggest(@RequestParam(name = "q", defaultValue = "") String q,
                                      @RequestParam(name = "rank", required = false) String rank) {
        return suggestionService.getSuggestionsForPrefix(q, RankMode.fromParam(rank));
    }
}
