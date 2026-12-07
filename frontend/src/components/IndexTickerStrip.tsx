import { memo } from 'react';
import type { IndexQuote } from '../types';

interface IndexTickerStripProps {
  indices: IndexQuote[];
}

const numFmt = new Intl.NumberFormat('en-IN', {
  minimumFractionDigits: 2,
  maximumFractionDigits: 2,
});

export const IndexTickerStrip = memo(function IndexTickerStrip({ indices }: IndexTickerStripProps) {
  if (!indices || indices.length === 0) {
    return null;
  }

  return (
    <div className="index-ticker-bar" aria-label="Live Market Indices">
      <div className="index-ticker-inner">
        {indices.map((q) => {
          const dirClass = q.change > 0 ? 'pos' : q.change < 0 ? 'neg' : '';
          const sign = q.change > 0 ? '+' : '';
          return (
            <div key={q.symbol} className="index-ticker-item">
              <span className="index-ticker-label">{q.label}</span>
              <span className="index-ticker-price num">{numFmt.format(q.lastPrice)}</span>
              <span className={`index-ticker-change num ${dirClass}`}>
                {sign}
                {numFmt.format(q.change)} ({sign}
                {q.changePct.toFixed(2)}%)
              </span>
            </div>
          );
        })}
      </div>
    </div>
  );
});
