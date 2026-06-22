import { useCallback, useEffect, useState } from "react";
import { Suggestion } from "@/types/Suggestion";
import { fetchTrending } from "@/services/trendingApi";

const POLL_MS = 15_000;

interface UseTrendingResult {
  trending: Suggestion[];
  refresh: () => void;
}

/** Loads the trending list and refreshes it periodically (and on demand). */
export function useTrendingQueries(): UseTrendingResult {
  const [trending, setTrending] = useState<Suggestion[]>([]);

  const refresh = useCallback(async () => {
    try {
      const response = await fetchTrending();
      setTrending(response.trending);
    } catch {
      // Trending is non-critical; leave the last good value on error.
    }
  }, []);

  useEffect(() => {
    refresh();
    const timer = setInterval(refresh, POLL_MS);
    return () => clearInterval(timer);
  }, [refresh]);

  return { trending, refresh };
}
