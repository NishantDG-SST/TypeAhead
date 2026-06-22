import { Suggestion } from "@/types/Suggestion";

interface TrendingListProps {
  trending: Suggestion[];
  onSelect: (text: string) => void;
}

export function TrendingList({ trending, onSelect }: TrendingListProps) {
  return (
    <section className="trending">
      <h2 className="trending-title">🔥 Trending searches</h2>
      {trending.length === 0 ? (
        <p className="trending-empty">No trending searches yet — submit a few searches.</p>
      ) : (
        <ol className="trending-list">
          {trending.map((item) => (
            <li key={item.text}>
              <button type="button" className="trending-item" onClick={() => onSelect(item.text)}>
                <span>{item.text}</span>
                <span className="trending-count">{item.count.toLocaleString()}</span>
              </button>
            </li>
          ))}
        </ol>
      )}
    </section>
  );
}
