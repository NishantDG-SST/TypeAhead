/** A trending query: the text and its recent (decayed) activity score. */
export interface TrendingQuery {
  text: string;
  count: number;
}
