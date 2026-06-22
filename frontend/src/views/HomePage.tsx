"use client";

import { useState } from "react";
import { SearchBar } from "@/components/SearchBar";
import { TrendingList } from "@/components/TrendingList";
import { useTrendingQueries } from "@/hooks/useTrendingQueries";

// Page-level view. Next.js reserves the `pages/` directory name for its legacy
// router, so App Router projects keep route components in `app/` and view
// components here.
export function HomePage() {
  const [query, setQuery] = useState("");
  const { trending, refresh } = useTrendingQueries();

  return (
    <main className="page">
      <h1 className="title">TypeAhead</h1>
      <p className="subtitle">Real-time search suggestions over real query data.</p>
      <SearchBar query={query} setQuery={setQuery} onSearched={refresh} />
      <TrendingList trending={trending} onSelect={setQuery} />
    </main>
  );
}
