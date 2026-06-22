import { Suggestion } from "@/types/Suggestion";

/** Response from GET /suggest. */
export interface SuggestionResponse {
  prefix: string;
  suggestions: Suggestion[];
}

/** Response from GET /trending. */
export interface TrendingResponse {
  trending: Suggestion[];
}

/** Response from POST /search. */
export interface SearchResponse {
  message: string;
}

/** Ranking mode for the suggestions API. */
export type RankMode = "recency" | "count";
