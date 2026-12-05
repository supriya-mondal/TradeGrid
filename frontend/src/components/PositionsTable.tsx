import { Fragment, useEffect, useState } from 'react';
import { formatPrice, formatSignedInr } from '../format';
import type { ManagedPosition, RiskStatusSnapshot } from '../types';

interface PositionsTableProps {
  positions: ManagedPosition[];
  closedPositions: ManagedPosition[];
  totalRealMtm: number;
  totalRealizedPnl: number;
  isPaperMode: boolean;
  exitActive: boolean;
  riskStatus: RiskStatusSnapshot | null;
  onToggleExclude: (symbol: string, excluded: boolean, allowNakedOverride?: boolean) => Promise<void>;
  onAutoLockHedge: (symbol: string) => Promise<void>;
  onClearPaperHistory: () => Promise<void>;
  onSyncPositions: () => Promise<void>;
  onExitPosition: (symbol: string) => Promise<void>;
}

type PositionTab = 'OPEN' | 'CLOSED';

export function PositionsTable({
  positions,
  closedPositions,
  totalRealMtm,
  totalRealizedPnl,
  isPaperMode,
  exitActive,
  riskStatus,
  onToggleExclude,
  onAutoLockHedge,
  onClearPaperHistory,
  onSyncPositions,
  onExitPosition,
}: PositionsTableProps) {
  const [activeTab, setActiveTab] = useState<PositionTab>('OPEN');
  const [clearing, setClearing] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [confirmExitSymbol, setConfirmExitSymbol] = useState<string | null>(null);

  useEffect(() => {
    if (exitActive) {
      setConfirmExitSymbol(null);
      return;
    }
    if (confirmExitSymbol && !positions.some((p) => p.tradingSymbol === confirmExitSymbol)) {
      setConfirmExitSymbol(null);
    }
  }, [exitActive, confirmExitSymbol, positions]);

  const handleSync = async () => {
    setSyncing(true);
    try {
      await onSyncPositions();
    } finally {
      setSyncing(false);
    }
  };

  const excludedMap = riskStatus?.excludedSymbols ?? {};
  const overrideMap = riskStatus?.allowNakedOverrides ?? {};
  const hedgeWarnings = riskStatus?.hedgeWarnings ?? {};
  const protectedHedges = new Set(riskStatus?.protectedHedgeSymbols ?? []);

  const hasPaperTrades = positions.length > 0 || closedPositions.length > 0;

  const handleClearHistory = async () => {
    setClearing(true);
    try {
      await onClearPaperHistory();
    } finally {
      setClearing(false);
    }
  };

  const totalClass = totalRealMtm > 0 ? 'pos' : totalRealMtm < 0 ? 'neg' : '';
  const realizedTotalClass = totalRealizedPnl > 0 ? 'pos' : totalRealizedPnl < 0 ? 'neg' : '';

  return (
    <section aria-labelledby="positions-table-heading">
      <div className="section-header">
        <h2 id="positions-table-heading" className="section-title">
          Positions
        </h2>

        <div className="tab-group" role="group" aria-label="Positions tabs">
          <button
            type="button"
            className={`tab-btn ${activeTab === 'OPEN' ? 'active' : ''}`}
            onClick={() => setActiveTab('OPEN')}
          >
            Open ({positions.length})
          </button>
          <button
            type="button"
            className={`tab-btn ${activeTab === 'CLOSED' ? 'active' : ''}`}
            onClick={() => setActiveTab('CLOSED')}
          >
            Closed ({closedPositions.length})
          </button>
          <button
            type="button"
            className="btn"
            style={{ fontSize: 11, padding: '2px 8px' }}
            disabled={syncing}
            onClick={handleSync}
            title="Sync latest positions from broker"
          >
            {syncing ? 'Syncing...' : 'Sync'}
          </button>
          {isPaperMode && hasPaperTrades && (
            <button
              type="button"
              className="btn-link"
              style={{ fontSize: 11, padding: '2px 6px', cursor: 'pointer' }}
              disabled={clearing}
              onClick={handleClearHistory}
            >
              {clearing ? 'Clearing...' : 'Clear Paper History'}
            </button>
          )}
        </div>
      </div>

      {activeTab === 'OPEN' ? (
        positions.length === 0 ? (
          <div className="empty-box">No open positions.</div>
        ) : (
          <div tabIndex={0} role="region" aria-labelledby="positions-table-heading" className="table-wrapper">
            <table>
              <thead>
                <tr>
                  <th title="Exclude from Global Profit/Loss/Lock & Exit All">Exclude</th>
                  <th>Product</th>
                  <th>Instrument</th>
                  <th className="num-col">Qty.</th>
                  <th className="num-col">Avg.</th>
                  <th className="num-col">Real Price</th>
                  <th className="num-col">Real P&amp;L</th>
                  <th>Status</th>
                  <th>Action</th>
                </tr>
              </thead>
              <tbody>
                {positions.map((pos) => {
                  const pnlClass =
                    pos.realPnl === null ? '' : pos.realPnl > 0 ? 'pos' : pos.realPnl < 0 ? 'neg' : '';
                  const qtyClass = pos.positionType === 'SHORT' ? 'sell-qty' : 'buy-qty';
                  const isExcluded = Boolean(excludedMap[pos.tradingSymbol]);
                  const isProtectedHedge = protectedHedges.has(pos.tradingSymbol);
                  const unexcludedHedges = hedgeWarnings[pos.tradingSymbol] ?? [];
                  const allowNaked = Boolean(overrideMap[pos.tradingSymbol]);
                  const showNoAsk = !pos.stale && pos.indeterminateAsk;
                  const hasFlag =
                    pos.thinBook ||
                    pos.stale ||
                    pos.illiquid ||
                    showNoAsk ||
                    isExcluded ||
                    isProtectedHedge;

                  return (
                    <Fragment key={pos.tradingSymbol}>
                      <tr className={isExcluded ? 'row-excluded' : ''}>
                        <td>
                          <input
                            type="checkbox"
                            aria-label={`Exclude ${pos.tradingSymbol} from Global Exit`}
                            checked={isExcluded}
                            onChange={(e) => onToggleExclude(pos.tradingSymbol, e.target.checked)}
                          />
                        </td>
                        <td>
                          <span className={`product-tag ${pos.product}`}>{pos.product}</span>
                        </td>
                        <th scope="row">
                          <span>{pos.tradingSymbol}</span>
                          <span className="exch-tag">{pos.exchange}</span>
                        </th>
                        <td className={`num-col num ${qtyClass}`}>
                          {pos.netQty} <span className="summary-sub">({pos.lots}L)</span>
                        </td>
                        <td className="num-col num">{formatPrice(pos.averagePrice)}</td>
                        <td className="num-col num">{formatPrice(pos.liveRealPrice)}</td>
                        <td className={`num-col num ${pnlClass}`} style={{ fontWeight: 500 }}>
                          {formatSignedInr(pos.realPnl)}
                        </td>
                        <td>
                          {isExcluded && <span className="status-tag warn">EXCLUDED</span>}
                          {isProtectedHedge && <span className="status-tag ok">HEDGE PROTECTED</span>}
                          {pos.thinBook && <span className="status-tag warn">THIN_BOOK</span>}
                          {pos.stale && <span className="status-tag danger">STALE</span>}
                          {pos.illiquid && <span className="status-tag warn">ILLIQUID</span>}
                          {showNoAsk && <span className="status-tag danger">NO ASK</span>}
                          {!hasFlag && <span className="summary-sub">OK</span>}
                        </td>
                        <td>
                          {confirmExitSymbol === pos.tradingSymbol ? (
                            <div style={{ display: 'inline-flex', gap: 4 }}>
                              <button
                                type="button"
                                className="btn btn-danger"
                                style={{ fontSize: 11, padding: '2px 7px' }}
                                disabled={exitActive}
                                onClick={() => {
                                  setConfirmExitSymbol(null);
                                  void onExitPosition(pos.tradingSymbol);
                                }}
                              >
                                Confirm Exit
                              </button>
                              <button
                                type="button"
                                className="btn"
                                style={{ fontSize: 11, padding: '2px 7px' }}
                                onClick={() => setConfirmExitSymbol(null)}
                              >
                                Cancel
                              </button>
                            </div>
                          ) : (
                            <button
                              type="button"
                              className="btn btn-danger"
                              style={{ fontSize: 11, padding: '2px 8px' }}
                              disabled={exitActive}
                              onClick={() => setConfirmExitSymbol(pos.tradingSymbol)}
                            >
                              Exit
                            </button>
                          )}
                        </td>
                      </tr>

                      {isExcluded && unexcludedHedges.length > 0 && (
                        <tr className="hedge-warning-row">
                          <td colSpan={9}>
                            <div className="hedge-warning-box">
                              <span>
                                <strong>Margin Safety Guard:</strong> Matching Long hedge(s){' '}
                                <strong>{unexcludedHedges.join(', ')}</strong> are unexcluded and will be
                                auto-protected during Global Exit unless locked or overridden.
                              </span>
                              <div className="hedge-warning-actions">
                                <button
                                  type="button"
                                  className="btn btn-blue"
                                  onClick={() => onAutoLockHedge(pos.tradingSymbol)}
                                >
                                  Auto-Lock Matching Long Hedge
                                </button>
                                <label className="one-click-toggle">
                                  <input
                                    type="checkbox"
                                    checked={allowNaked}
                                    onChange={(e) =>
                                      onToggleExclude(pos.tradingSymbol, true, e.target.checked)
                                    }
                                  />
                                  <span>Override — Allow Naked</span>
                                </label>
                              </div>
                            </div>
                          </td>
                        </tr>
                      )}
                    </Fragment>
                  );
                })}
              </tbody>
              <tfoot>
                <tr>
                  <td colSpan={6} className="num-col" style={{ color: 'var(--text-secondary)' }}>
                    Total Realizable MTM
                  </td>
                  <td className={`num-col num ${totalClass}`}>{formatSignedInr(totalRealMtm)}</td>
                  <td />
                  <td />
                </tr>
              </tfoot>
            </table>
          </div>
        )
      ) : closedPositions.length === 0 ? (
        <div className="empty-box">No closed positions today.</div>
      ) : (
        <div tabIndex={0} role="region" aria-label="Closed positions" className="table-wrapper">
          <table>
            <thead>
              <tr>
                <th>Product</th>
                <th>Instrument</th>
                <th className="num-col">Buy Qty</th>
                <th className="num-col">Sell Qty</th>
                <th className="num-col">Avg. Buy</th>
                <th className="num-col">Avg. Sell</th>
                <th className="num-col">Realized P&amp;L</th>
                <th>Status</th>
              </tr>
            </thead>
            <tbody>
              {closedPositions.map((pos) => {
                const pnlClass =
                  pos.realizedPnl > 0 ? 'pos' : pos.realizedPnl < 0 ? 'neg' : '';
                return (
                  <tr key={pos.tradingSymbol} className="row-excluded">
                    <td>
                      <span className={`product-tag ${pos.product}`}>{pos.product}</span>
                    </td>
                    <th scope="row">
                      <span>{pos.tradingSymbol}</span>
                      <span className="exch-tag">{pos.exchange}</span>
                    </th>
                    <td className="num-col num buy-qty">{pos.buyQty}</td>
                    <td className="num-col num sell-qty">{pos.sellQty}</td>
                    <td className="num-col num">{formatPrice(pos.buyAvg)}</td>
                    <td className="num-col num">{formatPrice(pos.sellAvg)}</td>
                    <td className={`num-col num ${pnlClass}`} style={{ fontWeight: 500 }}>
                      {formatSignedInr(pos.realizedPnl)}
                    </td>
                    <td>
                      <span className="status-tag ok">CLOSED</span>
                    </td>
                  </tr>
                );
              })}
            </tbody>
            <tfoot>
              <tr>
                <td colSpan={6} className="num-col" style={{ color: 'var(--text-secondary)' }}>
                  Total Realized P&amp;L
                </td>
                <td className={`num-col num ${realizedTotalClass}`}>
                  {formatSignedInr(totalRealizedPnl)}
                </td>
                <td />
              </tr>
            </tfoot>
          </table>
        </div>
      )}
    </section>
  );
}
