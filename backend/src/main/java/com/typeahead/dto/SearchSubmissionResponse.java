package com.typeahead.dto;

/** Response for POST /search. The submission is buffered, not written synchronously. */
public record SearchSubmissionResponse(String message) {
}
