package com.typeahead.dto;

import java.util.List;

/** API response for GET /trending. The count field carries the recent (decayed) activity. */
public record TrendingResponse(List<Suggestion> trending) {
}
