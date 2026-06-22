import { RankMode, SuggestionResponse } from "@/types/ApiResponse";

/** Fetches suggestions for a prefix from the backend (proxied via Next rewrites). */
export async function fetchSuggestions(prefix: string, rank: RankMode = "recency"): Promise<SuggestionResponse> {
  const response = await fetch(`/suggest?q=${encodeURIComponent(prefix)}&rank=${rank}`);
  if (!response.ok) {
    throw new Error(`Suggestion request failed: ${response.status}`);
  }
  return response.json();
}
