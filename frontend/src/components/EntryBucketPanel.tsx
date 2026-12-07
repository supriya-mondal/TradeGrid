import { memo, useEffect, useRef, useState } from 'react';
import { formatPrice } from '../format';
import type {
  BucketBarrierMode,
  BucketPreviewResponse,
  EntryBucketSnapshot,
  Instrument,
  InstrumentChainResponse,
  InstrumentQuote,
  ManagedPosition,
  UnderlyingInfo,
} from '../types';

interface EntryBucketPanelProps {
  buckets: EntryBucketSnapshot[];
  openPositions: ManagedPosition[];
  liveMarketClosed?: boolean;
  onUpdated: () => void;
}

interface DraftLeg {
  id: string;
  tradingSymbol: string;
  product: 'NRML' | 'MIS';
  side: 'BUY' | 'SELL';
  lots: number;
  desiredLimitPrice: string;
}

const DEFAULT_LEGS: DraftLeg[] = [
  {
    id: 'leg-1',
    tradingSymbol: 'NIFTY27000CE',
    product: 'NRML',
    side: 'BUY',
    lots: 1,
    desiredLimitPrice: '43.00',
  },
  {
    id: 'leg-2',
    tradingSymbol: 'NIFTY26000CE',
    product: 'NRML',
    side: 'SELL',
    lots: 1,
    desiredLimitPrice: '128.00',
  },
];

export const EntryBucketPanel = memo(function EntryBucketPanel({
  buckets,
  openPositions,
  liveMarketClosed = false,
  onUpdated,
}: EntryBucketPanelProps) {
  const dupDialogRef = useRef<HTMLDialogElement>(null);
  const [duplicateNotice, setDuplicateNotice] = useState<string[] | null>(null);
  const [builderOpen, setBuilderOpen] = useState(false);
  const [underlyings, setUnderlyings] = useState<UnderlyingInfo[]>([]);
  const [selectedUnderlying, setSelectedUnderlying] = useState('NIFTY');
  const [selectedExpiry, setSelectedExpiry] = useState('');
  const [atmInput, setAtmInput] = useState('');
  const [chain, setChain] = useState<InstrumentChainResponse | null>(null);
  const [loadingChain, setLoadingChain] = useState(false);

  const [legs, setLegs] = useState<DraftLeg[]>(DEFAULT_LEGS);
  const [sequential, setSequential] = useState(true);
  const [barrierMode, setBarrierMode] = useState<BucketBarrierMode>('BUCKET_BARRIER');
  const [preview, setPreview] = useState<BucketPreviewResponse | null>(null);
  const [previewError, setPreviewError] = useState<string | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [quotesBySymbol, setQuotesBySymbol] = useState<Record<string, InstrumentQuote>>({});
  const [submitting, setSubmitting] = useState(false);
  const [cancellingId, setCancellingId] = useState<string | null>(null);

  useEffect(() => {
    if (!builderOpen || underlyings.length > 0) return;
    fetch('/api/v1/instruments/underlyings')
      .then((res) => (res.ok ? res.json() : []))
      .then((list: UnderlyingInfo[]) => {
        setUnderlyings(list);
        if (list.length > 0) {
          const initial = list.find((u) => u.underlying === 'NIFTY') ?? list[0];
          setSelectedUnderlying(initial.underlying);
          setSelectedExpiry(initial.expiries[0] ?? '');
          setAtmInput(initial.atmStrike ? String(initial.atmStrike) : '');
        }
      })
      .catch(() => {});
  }, [builderOpen, underlyings.length]);

  useEffect(() => {
    if (!builderOpen || !selectedUnderlying) return;
    const controller = new AbortController();
    setLoadingChain(true);

    const params = new URLSearchParams({
      underlying: selectedUnderlying,
      strikesAroundAtm: '20',
    });
    if (selectedExpiry) {
      params.set('expiry', selectedExpiry);
    }
    const atmNum = Number(atmInput);
    if (atmInput.trim() !== '' && Number.isFinite(atmNum) && atmNum > 0) {
      params.set('atmOverride', String(atmNum));
    }

    fetch(`/api/v1/instruments/chain?${params.toString()}`, { signal: controller.signal })
      .then((res) => (res.ok ? res.json() : null))
      .then((data: InstrumentChainResponse | null) => {
        if (!data) return;
        setChain(data);
        if (!selectedExpiry && data.expiry) {
          setSelectedExpiry(data.expiry);
        }
        const availableSymbols = new Set(data.instruments.map((i) => i.tradingSymbol));
        setLegs((prev) =>
          prev.map((leg, idx) => {
            if (availableSymbols.has(leg.tradingSymbol) || data.instruments.length === 0) {
              return leg;
            }
            const atmCe =
              data.instruments.find(
                (i) => i.strike === data.atmStrike && i.optionType === 'CE',
              ) ?? data.instruments[0];
            const atmPe =
              data.instruments.find(
                (i) => i.strike === data.atmStrike && i.optionType === 'PE',
              ) ?? data.instruments[Math.min(1, data.instruments.length - 1)];
            const fallback = idx % 2 === 0 ? atmCe : atmPe;
            return { ...leg, tradingSymbol: fallback.tradingSymbol };
          }),
        );
      })
      .catch((err) => {
        if (err instanceof Error && err.name === 'AbortError') return;
      })
      .finally(() => setLoadingChain(false));

    return () => controller.abort();
  }, [builderOpen, selectedUnderlying, selectedExpiry, atmInput]);

  const legSymbolsKey = Array.from(new Set(legs.map((l) => l.tradingSymbol))).join(',');

  useEffect(() => {
    if (!builderOpen || !legSymbolsKey) return;
    let disposed = false;

    const loadQuotes = () => {
      fetch(`/api/v1/instruments/quotes?symbols=${encodeURIComponent(legSymbolsKey)}`)
        .then((res) => (res.ok ? res.json() : []))
        .then((items: InstrumentQuote[]) => {
          if (disposed || !Array.isArray(items)) return;
          setQuotesBySymbol((prev) => {
            const next = { ...prev };
            for (const q of items) {
              next[q.tradingSymbol] = q;
            }
            return next;
          });
        })
        .catch(() => {});
    };

    loadQuotes();
    if (liveMarketClosed) {
      return () => {
        disposed = true;
      };
    }
    const timer = window.setInterval(loadQuotes, 2500);
    return () => {
      disposed = true;
      window.clearInterval(timer);
    };
  }, [builderOpen, legSymbolsKey, liveMarketClosed]);

  useEffect(() => {
    if (!builderOpen || legs.length === 0) return;
    const valid = legs.every((l) => l.lots > 0 && Number(l.desiredLimitPrice) > 0);
    if (!valid) {
      setPreview(null);
      setPreviewLoading(false);
      return;
    }

    const controller = new AbortController();
    setPreviewLoading(true);
    const timer = window.setTimeout(() => {
      fetch('/api/v1/buckets/preview', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        signal: controller.signal,
        body: JSON.stringify({
          sequential,
          barrierMode,
          legs: legs.map((l) => ({
            tradingSymbol: l.tradingSymbol,
            product: l.product,
            side: l.side,
            lots: Number(l.lots),
            desiredLimitPrice: Number(l.desiredLimitPrice),
            useChaser: false,
          })),
        }),
      })
        .then(async (res) => {
          if (!res.ok) {
            const body = await res.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${res.status}`);
          }
          return res.json();
        })
        .then((data: BucketPreviewResponse) => {
          setPreview(data);
          setPreviewError(null);
        })
        .catch((err) => {
          if (err instanceof Error && err.name === 'AbortError') return;
          setPreviewError(err instanceof Error ? err.message : 'Preview failed');
        })
        .finally(() => setPreviewLoading(false));
    }, 200);

    return () => {
      window.clearTimeout(timer);
      controller.abort();
      setPreviewLoading(false);
    };
  }, [builderOpen, legs, sequential, barrierMode]);

  const handleUnderlyingChange = (nextUnderlying: string) => {
    setSelectedUnderlying(nextUnderlying);
    const info = underlyings.find((u) => u.underlying === nextUnderlying);
    setSelectedExpiry(info?.expiries[0] ?? '');
    setAtmInput(info?.atmStrike ? String(info.atmStrike) : '');
  };

  const chainInstruments: Instrument[] = chain?.instruments ?? [];

  useEffect(() => {
    const dialog = dupDialogRef.current;
    if (!dialog) return;
    if (duplicateNotice && duplicateNotice.length > 0 && !dialog.open) {
      dialog.showModal();
    } else if ((!duplicateNotice || duplicateNotice.length === 0) && dialog.open) {
      dialog.close();
    }
  }, [duplicateNotice]);

  const findDuplicateWarnings = (candidateLegs: DraftLeg[]): string[] => {
    const warnings: string[] = [];
    for (const leg of candidateLegs) {
      const match = openPositions.find(
        (pos) =>
          pos.netQty !== 0 &&
          pos.tradingSymbol === leg.tradingSymbol &&
          ((leg.side === 'BUY' && pos.netQty > 0) || (leg.side === 'SELL' && pos.netQty < 0)),
      );
      if (match) {
        const actionWord = leg.side === 'BUY' ? 'bought' : 'sold';
        const sign = match.netQty > 0 ? '+' : '';
        warnings.push(
          `${leg.tradingSymbol} is already ${actionWord} and open in your live positions (${sign}${match.netQty} qty / ${match.lots}L).`,
        );
      }
    }
    return Array.from(new Set(warnings));
  };

  const warnIfDuplicates = (candidateLegs: DraftLeg[]) => {
    const warnings = findDuplicateWarnings(candidateLegs);
    if (warnings.length > 0) {
      setDuplicateNotice(warnings);
    }
  };

  const addLeg = () => {
    const atmStrike = chain?.atmStrike;
    const defaultInst =
      (atmStrike != null
        ? chainInstruments.find((i) => i.strike === atmStrike && i.optionType === 'CE')
        : undefined) ?? chainInstruments[0];
    const fallbackSym = defaultInst?.tradingSymbol ?? 'NIFTY25500PE';
    const existingQuote = quotesBySymbol[fallbackSym];
    const initialPx = existingQuote?.ltp ?? existingQuote?.bestAsk ?? existingQuote?.bestBid;
    const nextLeg: DraftLeg = {
      id: `leg-${Date.now()}`,
      tradingSymbol: fallbackSym,
      product: 'NRML',
      side: 'BUY',
      lots: 1,
      desiredLimitPrice: initialPx != null && initialPx > 0 ? initialPx.toFixed(2) : '50.00',
    };
    setLegs((prev) => [...prev, nextLeg]);
    warnIfDuplicates([nextLeg]);
    if (!existingQuote) {
      fetch(`/api/v1/instruments/quotes?symbols=${encodeURIComponent(fallbackSym)}`)
        .then((res) => (res.ok ? res.json() : []))
        .then((items: InstrumentQuote[]) => {
          if (Array.isArray(items) && items.length > 0) {
            const q = items[0];
            setQuotesBySymbol((prev) => ({ ...prev, [q.tradingSymbol]: q }));
            applyQuotePriceForLeg(nextLeg.id, nextLeg.side, q);
          }
        })
        .catch(() => {});
    }
  };

  const removeLeg = (id: string) => {
    setLegs((prev) => (prev.length > 1 ? prev.filter((l) => l.id !== id) : prev));
  };

  const updateLeg = <K extends keyof DraftLeg>(id: string, key: K, value: DraftLeg[K]) => {
    setLegs((prev) => prev.map((l) => (l.id === id ? { ...l, [key]: value } : l)));
  };

  const handleLegSideToggle = (leg: DraftLeg) => {
    const nextSide: 'BUY' | 'SELL' = leg.side === 'BUY' ? 'SELL' : 'BUY';
    updateLeg(leg.id, 'side', nextSide);
    warnIfDuplicates([{ ...leg, side: nextSide }]);
  };

  const applyQuotePriceForLeg = (
    legId: string,
    side: 'BUY' | 'SELL',
    quote: InstrumentQuote | undefined,
    preferredPrice?: number | null,
  ) => {
    if (!quote) return;
    const price =
      preferredPrice ??
      (quote.ltp != null && quote.ltp > 0 ? quote.ltp : null) ??
      (side === 'BUY' ? quote.bestAsk : quote.bestBid);
    if (price != null && price > 0) {
      updateLeg(legId, 'desiredLimitPrice', price.toFixed(2));
    }
  };

  const handleLegSymbolChange = async (leg: DraftLeg, nextSymbol: string) => {
    updateLeg(leg.id, 'tradingSymbol', nextSymbol);
    warnIfDuplicates([{ ...leg, tradingSymbol: nextSymbol }]);
    const existing = quotesBySymbol[nextSymbol];
    if (existing && existing.ltp != null && existing.ltp > 0) {
      applyQuotePriceForLeg(leg.id, leg.side, existing);
      return;
    }
    try {
      const res = await fetch(`/api/v1/instruments/quotes?symbols=${encodeURIComponent(nextSymbol)}`);
      if (!res.ok) return;
      const items: InstrumentQuote[] = await res.json();
      if (items.length > 0) {
        const q = items[0];
        setQuotesBySymbol((prev) => ({ ...prev, [q.tradingSymbol]: q }));
        applyQuotePriceForLeg(leg.id, leg.side, q);
      }
    } catch {
      // ignore quote lookup errors
    }
  };

  const handleToggleBuilder = () => {
    setBuilderOpen((prev) => {
      const next = !prev;
      if (next) {
        warnIfDuplicates(legs);
      }
      return next;
    });
  };

  const handleSubmitBucket = async () => {
    setSubmitting(true);
    setPreviewError(null);
    try {
      const res = await fetch('/api/v1/buckets', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          sequential,
          barrierMode,
          legs: legs.map((l) => ({
            tradingSymbol: l.tradingSymbol,
            product: l.product,
            side: l.side,
            lots: Number(l.lots),
            desiredLimitPrice: Number(l.desiredLimitPrice),
            useChaser: false,
          })),
        }),
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      onUpdated();
    } catch (err) {
      setPreviewError(err instanceof Error ? err.message : 'Failed to submit basket');
    } finally {
      setSubmitting(false);
    }
  };

  const handleChaseLeg = async (bucketId: string, waveLegId: string) => {
    await fetch(
      `/api/v1/buckets/${encodeURIComponent(bucketId)}/legs/${encodeURIComponent(waveLegId)}/chase`,
      { method: 'POST' },
    );
    onUpdated();
  };

  const handleCancelBucket = async (bucketId: string) => {
    setCancellingId(bucketId);
    try {
      await fetch(`/api/v1/buckets/${encodeURIComponent(bucketId)}/cancel`, { method: 'POST' });
      onUpdated();
    } finally {
      setCancellingId((prev) => (prev === bucketId ? null : prev));
    }
  };

  const handleRetrySell = async (bucketId: string) => {
    await fetch(`/api/v1/buckets/${encodeURIComponent(bucketId)}/retry-sell`, { method: 'POST' });
    onUpdated();
  };

  const handleRemoveBucket = async (bucketId: string) => {
    const res = await fetch(`/api/v1/buckets/${encodeURIComponent(bucketId)}`, { method: 'DELETE' });
    if (res.ok) {
      onUpdated();
    }
  };

  const handleClearFinished = async () => {
    await fetch('/api/v1/buckets/finished', { method: 'DELETE' });
    onUpdated();
  };

  const currentInfo = underlyings.find((u) => u.underlying === selectedUnderlying);
  const expiries = chain?.availableExpiries ?? currentInfo?.expiries ?? [];
  const hasFinishedBuckets = buckets.some((b) => b.status !== 'RUNNING');

  return (
    <section className="basket-panel" aria-label="Order Basket">
      <div className="basket-header">
        <div className="risk-bar-title-group">
          <h2 className="section-title">Order Basket</h2>
          {buckets.length > 0 && <span className="summary-sub">{buckets.length} active/recent</span>}
        </div>

        <div className="basket-header-actions">
          {hasFinishedBuckets && (
            <button type="button" className="btn" onClick={handleClearFinished}>
              Clear Finished
            </button>
          )}
          <button
            type="button"
            className={`btn ${builderOpen ? '' : 'btn-blue'}`}
            onClick={handleToggleBuilder}
          >
            {builderOpen ? 'Close Basket' : '+ New Basket'}
          </button>
        </div>
      </div>

      {builderOpen && (
        <div className="basket-builder">
          <div className="basket-index-bar">
            <select
              className="exit-seq-select"
              aria-label="Underlying Index"
              value={selectedUnderlying}
              onChange={(e) => handleUnderlyingChange(e.target.value)}
            >
              {underlyings.length === 0 ? (
                <>
                  <option value="NIFTY">NIFTY</option>
                  <option value="BANKNIFTY">BANKNIFTY</option>
                  <option value="SENSEX">SENSEX</option>
                </>
              ) : (
                underlyings.map((u) => (
                  <option key={u.underlying} value={u.underlying}>
                    {u.underlying}
                  </option>
                ))
              )}
            </select>

            <select
              className="exit-seq-select"
              aria-label="Option Expiry"
              value={selectedExpiry}
              onChange={(e) => setSelectedExpiry(e.target.value)}
            >
              {expiries.length === 0 ? (
                <option value="">Nearest Expiry</option>
              ) : (
                expiries.map((exp) => (
                  <option key={exp} value={exp}>
                    {exp}
                  </option>
                ))
              )}
            </select>

            <div className="basket-atm-box">
              <span className="summary-sub">ATM</span>
              <input
                type="number"
                className="basket-atm-input num"
                step={chain?.strikeStep ?? currentInfo?.strikeStep ?? 50}
                aria-label="ATM Strike"
                value={atmInput}
                onChange={(e) => setAtmInput(e.target.value)}
              />
              <span className="summary-sub">
                {loadingChain ? 'Loading...' : `±20 strikes (${chainInstruments.length})`}
              </span>
            </div>

            <div className="basket-quick-actions">
              <button type="button" className="btn" onClick={addLeg}>
                + Add Leg
              </button>
            </div>
          </div>

          <div className="basket-rows">
            {legs.map((leg) => {
              const hasCurrentInChain = chainInstruments.some(
                (i) => i.tradingSymbol === leg.tradingSymbol,
              );
              const isBuy = leg.side === 'BUY';
              return (
                <div key={leg.id} className="basket-row">
                  <button
                    type="button"
                    className={`side-pill ${isBuy ? 'buy' : 'sell'}`}
                    title="Click to toggle Buy / Sell"
                    onClick={() => handleLegSideToggle(leg)}
                  >
                    {isBuy ? 'B' : 'S'}
                  </button>

                  <select
                    className="basket-symbol-select"
                    aria-label="Leg Instrument"
                    value={leg.tradingSymbol}
                    onChange={(e) => handleLegSymbolChange(leg, e.target.value)}
                  >
                    {!hasCurrentInChain && (
                      <option value={leg.tradingSymbol}>{leg.tradingSymbol}</option>
                    )}
                    {chainInstruments.map((inst) => (
                      <option key={inst.tradingSymbol} value={inst.tradingSymbol}>
                        {inst.strike} {inst.optionType} ({inst.tradingSymbol})
                      </option>
                    ))}
                  </select>

                  <button
                    type="button"
                    className={`product-tag ${leg.product} product-toggle`}
                    title="Click to toggle NRML / MIS"
                    onClick={() =>
                      updateLeg(leg.id, 'product', leg.product === 'NRML' ? 'MIS' : 'NRML')
                    }
                  >
                    {leg.product}
                  </button>

                  <div className="basket-num-group">
                    <span className="summary-sub">Lots</span>
                    <input
                      type="number"
                      min={1}
                      className="basket-num-input num"
                      style={{ width: 64 }}
                      aria-label="Lots"
                      value={leg.lots}
                      onChange={(e) => updateLeg(leg.id, 'lots', Number(e.target.value))}
                    />
                  </div>

                  <div className="basket-num-group">
                    <span className="summary-sub">₹</span>
                    <input
                      type="number"
                      step="0.05"
                      min="0.05"
                      className="basket-num-input num"
                      style={{ width: 84 }}
                      aria-label="Limit Price"
                      value={leg.desiredLimitPrice}
                      onChange={(e) => updateLeg(leg.id, 'desiredLimitPrice', e.target.value)}
                    />
                    {(() => {
                      const q = quotesBySymbol[leg.tradingSymbol];
                      if (!q) return null;
                      const ltpPx = q.ltp != null && q.ltp > 0 ? q.ltp : null;
                      const bookPx = isBuy ? q.bestAsk : q.bestBid;
                      const showBook = bookPx != null && bookPx > 0 && bookPx !== ltpPx;
                      if (ltpPx == null && !showBook) return null;
                      const tooltip = `LTP ${formatPrice(q.ltp)} / Bid ${formatPrice(q.bestBid)} / Ask ${formatPrice(q.bestAsk)} — Click to fill`;
                      return (
                        <>
                          {ltpPx != null && (
                            <button
                              type="button"
                              className="quote-fill-btn num"
                              title={tooltip}
                              onClick={() => applyQuotePriceForLeg(leg.id, leg.side, q, ltpPx)}
                            >
                              LTP {formatPrice(ltpPx)}
                            </button>
                          )}
                          {showBook && (
                            <button
                              type="button"
                              className="quote-fill-btn num"
                              title={tooltip}
                              onClick={() => applyQuotePriceForLeg(leg.id, leg.side, q, bookPx)}
                            >
                              {isBuy ? 'Ask' : 'Bid'} {formatPrice(bookPx)}
                            </button>
                          )}
                        </>
                      );
                    })()}
                  </div>

                  <button
                    type="button"
                    className="basket-remove-btn"
                    disabled={legs.length <= 1}
                    aria-label="Remove leg"
                    onClick={() => removeLeg(leg.id)}
                  >
                    ×
                  </button>
                </div>
              );
            })}
          </div>

          {previewError && (
            <div className="kite-banner danger" role="alert">
              {previewError}
            </div>
          )}

          <div className="basket-footer">
            <div className="basket-footer-options">
              <label className="one-click-toggle">
                <input
                  type="checkbox"
                  checked={sequential}
                  onChange={(e) => setSequential(e.target.checked)}
                />
                <span>Hedged Sequence (Buys → Sells)</span>
              </label>

              {sequential && (
                <select
                  className="exit-seq-select"
                  aria-label="Bucket Barrier Mode"
                  value={barrierMode}
                  onChange={(e) => setBarrierMode(e.target.value as BucketBarrierMode)}
                >
                  <option value="BUCKET_BARRIER">All Buys → All Sells</option>
                  <option value="PAIRED_BY_OPTION_TYPE">Pair CE / PE</option>
                </select>
              )}

              {preview && (
                <span className="wave-preview-pill">
                  {previewLoading ? 'Updating waves...' : preview.summary}
                </span>
              )}
            </div>

            <button
              type="button"
              className="btn btn-blue"
              disabled={submitting || legs.some((l) => l.lots <= 0 || Number(l.desiredLimitPrice) <= 0)}
              onClick={handleSubmitBucket}
            >
              {submitting ? 'Placing...' : 'Place Basket'}
            </button>
          </div>
        </div>
      )}

      {buckets.length > 0 && (
        <div className="bucket-monitor-list">
          {buckets.map((bucket) => {
            const isHalted =
              bucket.status === 'HALTED_NEEDS_ATTENTION' || bucket.status === 'RECOVERY_PAUSED';
            const isRunning = bucket.status === 'RUNNING';
            return (
              <div
                key={bucket.bucketId}
                className={`bucket-card ${bucket.legInAlert ? 'leg-in-alert' : ''}`}
              >
                <div className="bucket-card-head">
                  <div>
                    <strong>{bucket.bucketId}</strong>
                    <span className="exch-tag">{bucket.summary}</span>
                  </div>

                  <div className="bucket-card-actions">
                    <span
                      className={`status-tag ${
                        isHalted ? 'danger' : bucket.status === 'COMPLETED' ? 'ok' : 'warn'
                      }`}
                    >
                      {bucket.status}
                    </span>
                    {isHalted && (
                      <button
                        type="button"
                        className="btn btn-orange"
                        onClick={() => handleRetrySell(bucket.bucketId)}
                      >
                        Retry Sell
                      </button>
                    )}
                    {(isRunning || isHalted) && (
                      <button
                        type="button"
                        className="btn"
                        disabled={cancellingId === bucket.bucketId}
                        onClick={() => handleCancelBucket(bucket.bucketId)}
                      >
                        {cancellingId === bucket.bucketId ? 'Cancelling...' : 'Cancel'}
                      </button>
                    )}
                    {!isRunning && (
                      <button
                        type="button"
                        className="basket-remove-btn"
                        title="Remove from list"
                        aria-label={`Remove ${bucket.bucketId}`}
                        onClick={() => handleRemoveBucket(bucket.bucketId)}
                      >
                        ×
                      </button>
                    )}
                  </div>
                </div>

                {bucket.legInAlert && (
                  <div className="kite-banner warn" role="status">
                    Leg-In Alert: Buy filled while Sell leg is resting or requires attention.
                  </div>
                )}

                <div className="bucket-waves-grid">
                  {bucket.waves.map((wave) => (
                    <div key={wave.waveId} className="wave-card">
                      <div className="wave-card-head">
                        <span>
                          Wave {wave.waveIndex}/{bucket.waves.length}
                        </span>
                        <span
                          className={`status-tag ${
                            wave.status === 'HALTED_NEEDS_ATTENTION'
                              ? 'danger'
                              : wave.status === 'COMPLETED'
                                ? 'ok'
                                : 'warn'
                          }`}
                        >
                          {wave.status}
                        </span>
                      </div>

                      {wave.legs.map((slice) => (
                        <div key={slice.waveLegId} className="wave-slice-row">
                          <div className="chaser-main">
                            <span className={slice.side === 'BUY' ? 'buy-qty' : 'sell-qty'}>
                              {slice.side}
                            </span>
                            <span className="chaser-symbol">{slice.tradingSymbol}</span>
                            <span className="num">
                              {slice.lots}L ({slice.filledQty}/{slice.quantity})
                            </span>
                            <span className="num">@ {formatPrice(slice.limitPrice)}</span>
                            {slice.retryCount > 0 && (
                              <span className="status-tag warn">Retry {slice.retryCount}/3</span>
                            )}
                          </div>

                          <div className="chaser-right">
                            <span
                              className={`status-tag ${
                                slice.status === 'REJECTED'
                                  ? 'danger'
                                  : slice.status === 'FILLED'
                                    ? 'ok'
                                    : 'warn'
                              }`}
                            >
                              {slice.status}
                            </span>
                            {slice.status === 'SUBMITTED' && (
                              <button
                                type="button"
                                className="btn btn-orange"
                                onClick={() => handleChaseLeg(bucket.bucketId, slice.waveLegId)}
                              >
                                Chase Now
                              </button>
                            )}
                          </div>
                        </div>
                      ))}
                    </div>
                  ))}
                </div>
              </div>
            );
          })}
        </div>
      )}

      <dialog
        ref={dupDialogRef}
        aria-labelledby="duplicate-trade-title"
        onClose={() => setDuplicateNotice(null)}
      >
        <div className="kite-dialog-header orange">
          <h1 id="duplicate-trade-title">Duplicate Trade Notice</h1>
          <button
            type="button"
            className="kite-dialog-close"
            onClick={() => setDuplicateNotice(null)}
            aria-label="Close"
          >
            ×
          </button>
        </div>

        <div className="kite-dialog-body">
          <div className="kite-banner warn" role="status">
            <div>
              <strong>Same strike &amp; side already open in live positions:</strong>
              <ul style={{ margin: '6px 0 0 18px', padding: 0 }}>
                {(duplicateNotice ?? []).map((msg) => (
                  <li key={msg}>{msg}</li>
                ))}
              </ul>
            </div>
          </div>
          <div className="summary-sub">
            No automatic action has been taken. You may keep or adjust this leg before placing your basket.
          </div>
        </div>

        <div className="kite-dialog-footer">
          <button
            type="button"
            className="btn btn-orange"
            autoFocus
            onClick={() => setDuplicateNotice(null)}
          >
            OK
          </button>
        </div>
      </dialog>
    </section>
  );
});
