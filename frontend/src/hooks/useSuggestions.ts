import { useEffect, useState } from "react";
import { Suggestion } from "@/types/Suggestion";
import { RankMode } from "@/types/ApiResponse";
import { fetchSuggestions } from "@/services/suggestionApi";

const DEBOUNCE_MS = 150;

interface UseSuggestionsResult {
  suggestions: Suggestion[];
  loading: boolean;
  error: string | null;
}

/** Debounced suggestion lookup for the current prefix and ranking mode. */
export function useSuggestions(prefix: string, rank: RankMode): UseSuggestionsResult {
  const [suggestions, setSuggestions] = useState<Suggestion[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    const trimmed = prefix.trim();
    if (!trimmed) {
      setSuggestions([]);
      setLoading(false);
      setError(null);
      return;
    }

    let cancelled = false;
    setLoading(true);
    setError(null);
    const timer = setTimeout(async () => {
      try {
        const response = await fetchSuggestions(trimmed, rank);
        if (!cancelled) {
          setSuggestions(response.suggestions);
        }
      } catch {
        if (!cancelled) {
          setSuggestions([]);
          setError("Could not load suggestions");
        }
      } finally {
        if (!cancelled) {
          setLoading(false);
        }
      }
    }, DEBOUNCE_MS);

    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [prefix, rank]);

  return { suggestions, loading, error };
}
