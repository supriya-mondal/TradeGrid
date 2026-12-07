import { useEffect, useRef, useState, type FormEvent } from 'react';
import { formatPrice } from '../format';
import type {
  InstrumentDepthView,
  LiveDepthLevel,
  LiveDepthSnapshot,
  ManagedPosition,
  OrderDepthRow,
} from '../types';

interface PositionExitModalProps {
  position: ManagedPosition | null;
  subscribeDepth: (listener: (updates: LiveDepthSnapshot[]) => void) => () => void;
  onClose: () => void;
  onOrderPlaced: () => void;
}

function formatExpiryShort(isoDate: string | null): string {
  if (!isoDate) return '';
  try {
    const dt = new Date(`${isoDate}T00:00:00`);
    const day = dt.getDate();
    const mon = dt.toLocaleString('en-US', { month: 'short' });
    return `${day} ${mon}`;
  } catch {
    return isoDate;
  }
}

function formatPositionTitle(pos: ManagedPosition): string {
  if (pos.underlying && pos.strike != null && pos.optionType) {
    const exp = formatExpiryShort(pos.expiry);
    return `${pos.underlying}${exp ? ` ${exp}` : ''} ${pos.strike} ${pos.optionType}`;
  }
  return pos.tradingSymbol;
}

function mapLiveLevels(levels: LiveDepthLevel[] | undefined, lotSize: number): OrderDepthRow[] {
  if (!levels || levels.length === 0) return [];
  const safeLot = Math.max(1, lotSize);
  return levels.slice(0, 3).map((l) => ({
    price: l.price,
    quantity: l.quantity,
    lots: l.quantity > 0 ? Math.max(1, Math.round(l.quantity / safeLot)) : 0,
    orders: l.orders,
  }));
}

export function PositionExitModal({
  position,
  subscribeDepth,
  onClose,
  onOrderPlaced,
}: PositionExitModalProps) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const [depthView, setDepthView] = useState<InstrumentDepthView | null>(null);
  const [liveDepth, setLiveDepth] = useState<LiveDepthSnapshot | null>(null);
  const [lots, setLots] = useState(1);
  const [price, setPrice] = useState('');
  const [dirty, setDirty] = useState(false);
  const [loadingDepth, setLoadingDepth] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const open = position !== null;

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open && !dialog.open) {
      dialog.showModal();
    } else if (!open && dialog.open) {
      dialog.close();
    }
  }, [open]);

  // Fallback light-dismiss for browsers without native dialog closedby support
  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog || 'closedBy' in HTMLDialogElement.prototype) return;
    let pressedOutside = false;
    const isOutside = (e: PointerEvent) => {
      const r = dialog.getBoundingClientRect();
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
    };
    const onDown = (e: PointerEvent) => {
      pressedOutside = isOutside(e);
    };
    const onUp = (e: PointerEvent) => {
      if (pressedOutside && isOutside(e)) {
        dialog.close();
      }
      pressedOutside = false;
    };
    dialog.addEventListener('pointerdown', onDown);
    dialog.addEventListener('pointerup', onUp);
    return () => {
      dialog.removeEventListener('pointerdown', onDown);
      dialog.removeEventListener('pointerup', onUp);
    };
  }, []);

  useEffect(() => {
    if (!position) {
      setDepthView(null);
      setLiveDepth(null);
      setError(null);
      return;
    }

    const isShort = position.positionType === 'SHORT';
    const initialPx =
      (position.liveRealPrice != null && position.liveRealPrice > 0
        ? position.liveRealPrice
        : position.averagePrice) || 0;

    setLots(Math.max(1, position.lots));
    setPrice(initialPx > 0 ? initialPx.toFixed(2) : '');
    setDirty(false);
    setLiveDepth(null);
    setDepthView(null);
    setError(null);
    setLoadingDepth(true);

    const controller = new AbortController();
    fetch(`/api/v1/orders/depth?symbol=${encodeURIComponent(position.tradingSymbol)}`, {
      signal: controller.signal,
    })
      .then(async (res) => {
        if (!res.ok) {
          const body = await res.json().catch(() => ({}));
          throw new Error(body.error || `HTTP ${res.status}`);
        }
        return res.json();
      })
      .then((data: InstrumentDepthView) => {
        setDepthView(data);
        const preferred =
          (data.ltp != null && data.ltp > 0 ? data.ltp : null) ??
          (isShort ? data.bestAsk : data.bestBid) ??
          (isShort ? data.bestBid : data.bestAsk);
        if (preferred != null && preferred > 0) {
          setPrice((prev) => {
            if (dirty) return prev;
            return preferred.toFixed(2);
          });
        }
      })
      .catch((err) => {
        if (err instanceof Error && err.name === 'AbortError') return;
        setError(err instanceof Error ? err.message : 'Failed to load market depth');
      })
      .finally(() => setLoadingDepth(false));

    return () => controller.abort();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [position?.tradingSymbol]);

  useEffect(() => {
    if (!position) return;
    return subscribeDepth((updates) => {
      const match = updates.find((u) => u.tradingSymbol === position.tradingSymbol);
      if (!match) return;
      setLiveDepth((prev) => {
        if (prev && match.bids.length === 0 && match.asks.length === 0) {
          return { ...match, bids: prev.bids, asks: prev.asks };
        }
        return match;
      });
    });
  }, [position, subscribeDepth]);

  const isShort = position?.positionType === 'SHORT';
  const exitSide: 'BUY' | 'SELL' = isShort ? 'BUY' : 'SELL';
  const lotSize = depthView?.lotSize ?? position?.lotSize ?? 1;
  const tickSize = depthView?.tickSize ?? 0.05;
  const maxLotsPerOrder = depthView?.maxLotsPerOrder ?? 27;

  const visibleBids = liveDepth
    ? mapLiveLevels(liveDepth.bids, lotSize)
    : (depthView?.bids ?? []).slice(0, 3);
  const visibleAsks = liveDepth
    ? mapLiveLevels(liveDepth.asks, lotSize)
    : (depthView?.asks ?? []).slice(0, 3);
  const totalBidLots = visibleBids.reduce((sum, b) => sum + b.lots, 0);
  const totalAskLots = visibleAsks.reduce((sum, a) => sum + a.lots, 0);

  const ltp = liveDepth?.ltp && liveDepth.ltp > 0 ? liveDepth.ltp : depthView?.ltp ?? null;
  const bestBid = visibleBids[0]?.price ?? depthView?.bestBid ?? null;
  const bestAsk = visibleAsks[0]?.price ?? depthView?.bestAsk ?? null;

  const setLimitPrice = (next: number | null) => {
    if (next == null || next <= 0) return;
    setPrice(next.toFixed(2));
    setDirty(true);
    setError(null);
  };

  const handleSyncLtp = () => {
    const target = ltp ?? (isShort ? bestAsk : bestBid) ?? (isShort ? bestBid : bestAsk);
    if (target == null || target <= 0) {
      setError('No live LTP quote available yet.');
      return;
    }
    setLimitPrice(target);
  };

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (!position) return;

    const parsedLots = Number(lots);
    const parsedPrice = Number(price);
    if (!Number.isFinite(parsedLots) || parsedLots < 1) {
      setError('Lots must be >= 1.');
      return;
    }
    if (!Number.isFinite(parsedPrice) || parsedPrice <= 0) {
      setError('Enter a valid LIMIT price > 0.');
      return;
    }

    setSubmitting(true);
    setError(null);
    try {
      const res = await fetch('/api/v1/orders', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          tradingSymbol: position.tradingSymbol,
          product: position.product,
          side: exitSide,
          lots: parsedLots,
          price: parsedPrice,
          tag: 'MANUAL_EXIT',
        }),
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      onOrderPlaced();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to place exit order');
    } finally {
      setSubmitting(false);
    }
  };

  const rows = [0, 1, 2];

  return (
    <dialog
      ref={dialogRef}
      className="exit-order-dialog"
      aria-labelledby="position-exit-title"
      onClose={onClose}
      {...({ closedby: 'any' } as Record<string, unknown>)}
    >
      {position && (
        <>
          <div className={`kite-dialog-header ${isShort ? 'blue' : 'danger'}`}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              <span className={`order-side-badge ${isShort ? 'buy' : 'sell'}`}>{exitSide}</span>
              <h1 id="position-exit-title">{formatPositionTitle(position)}</h1>
              <span className={`product-tag ${position.product}`}>{position.product}</span>
            </div>
            <button type="button" className="kite-dialog-close" onClick={onClose} aria-label="Close">
              ×
            </button>
          </div>

          <form id="position-exit-form" onSubmit={handleSubmit}>
            <div className="kite-dialog-body exit-dialog-body">
              <div className="exit-pos-meta num">
                <span>
                  Open: <strong>{position.netQty > 0 ? `+${position.netQty}` : position.netQty}</strong> ({position.lots}L)
                </span>
                <span>Avg: {formatPrice(position.averagePrice)}</span>
                <span>{position.tradingSymbol}</span>
              </div>

              <div className="exit-depth-wrap">
                <table className="depth-book-table">
                  <thead>
                    <tr>
                      <th>ORD</th>
                      <th className="num-col">LOTS</th>
                      <th className="num-col">BIDS</th>
                      <th className="num-col">OFFERS</th>
                      <th className="num-col">LOTS</th>
                      <th className="num-col">ORD</th>
                    </tr>
                  </thead>
                  <tbody>
                    {rows.map((idx) => {
                      const bid = visibleBids[idx];
                      const ask = visibleAsks[idx];
                      return (
                        <tr key={idx}>
                          <td className="num">{bid ? bid.orders : '—'}</td>
                          <td className="num-col num buy-qty">{bid ? bid.lots : '—'}</td>
                          <td className="num-col num">
                            {bid ? (
                              <button
                                type="button"
                                className="depth-price-btn bid"
                                title="Click to use this Bid price"
                                onClick={() => setLimitPrice(bid.price)}
                              >
                                {bid.price.toFixed(2)}
                              </button>
                            ) : (
                              '—'
                            )}
                          </td>
                          <td className="num-col num">
                            {ask ? (
                              <button
                                type="button"
                                className="depth-price-btn ask"
                                title="Click to use this Offer price"
                                onClick={() => setLimitPrice(ask.price)}
                              >
                                {ask.price.toFixed(2)}
                              </button>
                            ) : (
                              '—'
                            )}
                          </td>
                          <td className="num-col num sell-qty">{ask ? ask.lots : '—'}</td>
                          <td className="num-col num">{ask ? ask.orders : '—'}</td>
                        </tr>
                      );
                    })}
                  </tbody>
                  <tfoot>
                    <tr>
                      <td />
                      <td className="num-col num buy-qty">{totalBidLots}</td>
                      <td className="num-col buy-qty">TOTAL</td>
                      <td className="num-col sell-qty">TOTAL</td>
                      <td className="num-col num sell-qty">{totalAskLots}</td>
                      <td />
                    </tr>
                  </tfoot>
                </table>
              </div>

              <div className="exit-quick-sync">
                <button
                  type="button"
                  className="quote-fill-btn num"
                  disabled={ltp == null || ltp <= 0}
                  onClick={handleSyncLtp}
                  title="Sync limit price with Last Traded Price"
                >
                  ↻ LTP {ltp != null && ltp > 0 ? formatPrice(ltp) : loadingDepth ? '...' : '—'}
                </button>
                {bestBid != null && bestBid > 0 && (
                  <button
                    type="button"
                    className="quote-fill-btn num"
                    onClick={() => setLimitPrice(bestBid)}
                    title="Use best Bid price"
                  >
                    Bid {formatPrice(bestBid)}
                  </button>
                )}
                {bestAsk != null && bestAsk > 0 && (
                  <button
                    type="button"
                    className="quote-fill-btn num"
                    onClick={() => setLimitPrice(bestAsk)}
                    title="Use best Offer price"
                  >
                    Ask {formatPrice(bestAsk)}
                  </button>
                )}
                <span className="summary-sub" style={{ marginLeft: 'auto' }}>
                  LIMIT only
                </span>
              </div>

              <div className="form-grid">
                <label className="field">
                  Lots (Qty: {Math.max(1, lots) * lotSize})
                  <input
                    type="number"
                    min={1}
                    max={Math.max(1, position.lots)}
                    className="num"
                    value={lots}
                    onChange={(e) => {
                      setLots(Number(e.target.value));
                      setError(null);
                    }}
                  />
                </label>

                <label className="field">
                  Limit Price (₹)
                  <input
                    type="number"
                    step={tickSize}
                    min={tickSize}
                    className="num"
                    autoFocus
                    value={price}
                    onChange={(e) => {
                      setPrice(e.target.value);
                      setDirty(true);
                      setError(null);
                    }}
                  />
                </label>
              </div>

              {lots > maxLotsPerOrder && (
                <div className="summary-sub">
                  Exceeds {maxLotsPerOrder}L freeze limit — will auto-split into freeze-safe slices.
                </div>
              )}

              {error && (
                <div className="kite-banner danger" role="alert" style={{ padding: '6px 10px' }}>
                  {error}
                </div>
              )}
            </div>

            <div className="kite-dialog-footer">
              <button type="button" className="btn" disabled={submitting} onClick={onClose}>
                Cancel
              </button>
              <button
                type="submit"
                className={`btn ${isShort ? 'btn-blue' : 'btn-danger'}`}
                disabled={submitting}
              >
                {submitting ? 'Placing...' : `${exitSide} ${lots}L`}
              </button>
            </div>
          </form>
        </>
      )}
    </dialog>
  );
}
