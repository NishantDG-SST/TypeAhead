"use client";

import { useState } from "react";
import { useSuggestions } from "@/hooks/useSuggestions";
import { SuggestionDropdown } from "@/components/SuggestionDropdown";
import { LoadingSpinner } from "@/components/LoadingSpinner";
import { submitSearch } from "@/services/searchApi";
import { Suggestion } from "@/types/Suggestion";
import { RankMode } from "@/types/ApiResponse";

const ClockIcon = () => (
  <svg className="tab-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
    <circle cx="12" cy="12" r="9" />
    <path d="M12 7v5l3 2" />
  </svg>
);

const BarsIcon = () => (
  <svg className="tab-icon" viewBox="0 0 24 24" fill="currentColor">
    <rect x="3" y="12" width="4" height="8" rx="1" />
    <rect x="10" y="6" width="4" height="14" rx="1" />
    <rect x="17" y="3" width="4" height="17" rx="1" />
  </svg>
);

const SearchIcon = () => (
  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
    <circle cx="11" cy="11" r="7" />
    <path d="M21 21l-4.3-4.3" />
  </svg>
);

interface SearchBarProps {
  /** Called after a successful search so the parent can refresh trending. */
  onSearched?: () => void;
  query: string;
  setQuery: (value: string) => void;
}

export function SearchBar({ onSearched, query, setQuery }: SearchBarProps) {
  const [rank, setRank] = useState<RankMode>("recency");
  const [activeIndex, setActiveIndex] = useState(-1);
  const [open, setOpen] = useState(true);
  const [message, setMessage] = useState<string | null>(null);
  const { suggestions, loading, error } = useSuggestions(query, rank);

  const showDropdown = open && suggestions.length > 0;

  async function runSearch(value: string) {
    const trimmed = value.trim();
    if (!trimmed) return;
    setQuery(trimmed);
    setOpen(false);
    setActiveIndex(-1);
    try {
      const response = await submitSearch(trimmed);
      setMessage(`${response.message}: “${trimmed}”`);
      onSearched?.();
    } catch {
      setMessage("Search failed — please try again");
    }
  }

  function onKeyDown(event: React.KeyboardEvent<HTMLInputElement>) {
    if (!showDropdown && event.key !== "Enter") return;
    switch (event.key) {
      case "ArrowDown":
        event.preventDefault();
        setActiveIndex((i) => (i + 1) % suggestions.length);
        break;
      case "ArrowUp":
        event.preventDefault();
        setActiveIndex((i) => (i <= 0 ? suggestions.length - 1 : i - 1));
        break;
      case "Enter":
        event.preventDefault();
        if (activeIndex >= 0 && activeIndex < suggestions.length) {
          void runSearch(suggestions[activeIndex].text);
        } else {
          void runSearch(query);
        }
        break;
      case "Escape":
        setOpen(false);
        setActiveIndex(-1);
        break;
    }
  }

  function onSelect(suggestion: Suggestion) {
    void runSearch(suggestion.text);
  }

  return (
    <div className="search">
      <div className="rank-tabs" role="tablist" aria-label="Ranking mode">
        <button
          type="button"
          role="tab"
          aria-selected={rank === "recency"}
          className={`rank-tab${rank === "recency" ? " active" : ""}`}
          onClick={() => setRank("recency")}
        >
          <ClockIcon />
          <span>Recency-aware</span>
        </button>
        <button
          type="button"
          role="tab"
          aria-selected={rank === "count"}
          className={`rank-tab${rank === "count" ? " active" : ""}`}
          onClick={() => setRank("count")}
        >
          <BarsIcon />
          <span>All-time count</span>
        </button>
      </div>

      <div className="search-card">
        <form
          className={`search-input-row${showDropdown ? " with-results" : ""}`}
          onSubmit={(event) => {
            event.preventDefault();
            void runSearch(query);
          }}
        >
          <input
            className="search-input"
            type="text"
            value={query}
            placeholder="Search…"
            autoFocus
            role="combobox"
            aria-expanded={showDropdown}
            aria-autocomplete="list"
            onChange={(event) => {
              setQuery(event.target.value);
              setMessage(null);
              setOpen(true);
              setActiveIndex(-1);
            }}
            onKeyDown={onKeyDown}
            onFocus={() => setOpen(true)}
          />
          {loading ? (
            <LoadingSpinner />
          ) : (
            <button type="submit" className="search-icon-btn" aria-label="Search">
              <SearchIcon />
            </button>
          )}
        </form>

        {showDropdown && (
          <SuggestionDropdown
            suggestions={suggestions}
            activeIndex={activeIndex}
            prefix={query}
            onSelect={onSelect}
          />
        )}
      </div>

      {error && <p className="error">{error}</p>}
      {message && <p className="submitted">{message}</p>}
    </div>
  );
}
