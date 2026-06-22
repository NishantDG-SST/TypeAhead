import { TrendingResponse } from "@/types/ApiResponse";

/** Fetches the global trending queries. */
export async function fetchTrending(): Promise<TrendingResponse> {
  const response = await fetch("/trending");
  if (!response.ok) {
    throw new Error(`Trending request failed: ${response.status}`);
  }
  return response.json();
}
