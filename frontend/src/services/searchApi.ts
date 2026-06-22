import { SearchResponse } from "@/types/ApiResponse";

/** Submits a search query; returns the dummy { message: "Searched" } response. */
export async function submitSearch(query: string): Promise<SearchResponse> {
  const response = await fetch("/search", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ query }),
  });
  if (!response.ok) {
    throw new Error(`Search submission failed: ${response.status}`);
  }
  return response.json();
}
