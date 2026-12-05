import type { FeedHealthStatus } from '../types';

interface FeedStaleBannerProps {
  feedHealth: FeedHealthStatus;
}

export function FeedStaleBanner({ feedHealth }: FeedStaleBannerProps) {
  if (feedHealth.healthy) return null;

  const symbols = Array.from(
    new Set([...feedHealth.staleSymbols, ...feedHealth.indeterminateAskSymbols]),
  );
  const summary =
    symbols.length === 0
      ? 'Waiting for live market depth.'
      : symbols.length <= 2
        ? `Waiting for live quotes on ${symbols.join(', ')}.`
        : `Waiting for live quotes on ${symbols.length} instruments.`;

  return (
    <div className="kite-banner danger" role="alert" title={symbols.join(', ')}>
      <div>
        <strong>Feed Stale — Auto-Exit Paused:</strong> <span>{summary}</span>
      </div>
    </div>
  );
}
