import { useEffect, useState } from 'react';
import { formatPrice } from '../format';
import type { EntryBucketSnapshot, ManagedPosition, OpenOrderDepthView } from '../types';
import { EntryBucketPanel } from './EntryBucketPanel';

interface OrdersPageProps {
  orders: OpenOrderDepthView[];
  buckets: EntryBucketSnapshot[];
  openPositions: ManagedPosition[];
  onRefresh: () => Promise<void>;
}

interface OrderDraft {
  price: string;
  lots: number;
  dirty: boolean;
}

interface OrderFeedback {
  type: 'ok' | 'danger';
  text: string;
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

function formatInstrumentTitle(order: OpenOrderDepthView): string {
  if (order.underlying && order.strike != null && order.optionType) {
    const exp = formatExpiryShort(order.expiry);
    return `${order.underlying}${exp ? ` ${exp}` : ''} ${order.strike} ${order.optionType}`;
  }
  return order.tradingSymbol;
}

export function OrdersPage({ orders, buckets, openPositions, onRefresh }: OrdersPageProps) {
  const [drafts, setDrafts] = useState<Record<string, OrderDraft>>({});
  const [submittingId, setSubmittingId] = useState<string | null>(null);
  const [confirmCancelId, setConfirmCancelId] = useState<string | null>(null);
  const [feedbackById, setFeedbackById] = useState<Record<string, OrderFeedback>>({});
  const [refreshing, setRefreshing] = useState(false);

  useEffect(() => {
    setDrafts((prev) => {
      const next: Record<string, OrderDraft> = {};
      for (const ord of orders) {
        const existing = prev[ord.orderId];
        if (existing && existing.dirty) {
          next[ord.orderId] = existing;
        } else {
          next[ord.orderId] = {
            price: ord.price.toFixed(2),
            lots: ord.lots,
            dirty: false,
          };
        }
      }
      return next;
    });
    if (confirmCancelId && !orders.some((o) => o.orderId === confirmCancelId)) {
      setConfirmCancelId(null);
    }
  }, [orders, confirmCancelId]);

  const updateDraft = (orderId: string, patch: Partial<OrderDraft>) => {
    setDrafts((prev) => {
      const current = prev[orderId] ?? { price: '0.00', lots: 1, dirty: true };
      return {
        ...prev,
        [orderId]: { ...current, ...patch, dirty: true },
      };
    });
  };

  const handleSyncBid = (order: OpenOrderDepthView) => {
    const target = order.bestBid ?? order.ltp;
    if (target == null || target <= 0) {
      setFeedbackById((prev) => ({
        ...prev,
        [order.orderId]: { type: 'danger', text: 'No live Bid quote available yet.' },
      }));
      return;
    }
    updateDraft(order.orderId, { price: target.toFixed(2) });
    setFeedbackById((prev) => {
      const copy = { ...prev };
      delete copy[order.orderId];
      return copy;
    });
  };

  const handleModifyOrder = async (order: OpenOrderDepthView) => {
    const draft = drafts[order.orderId];
    if (!draft) return;
    const parsedPrice = Number(draft.price);
    const parsedLots = Number(draft.lots);
    if (!Number.isFinite(parsedPrice) || parsedPrice <= 0) {
      setFeedbackById((prev) => ({
        ...prev,
        [order.orderId]: { type: 'danger', text: 'Enter a valid limit price > 0.' },
      }));
      return;
    }
    if (!Number.isFinite(parsedLots) || parsedLots < 1) {
      setFeedbackById((prev) => ({
        ...prev,
        [order.orderId]: { type: 'danger', text: 'Lots must be >= 1.' },
      }));
      return;
    }

    setSubmittingId(order.orderId);
    setFeedbackById((prev) => {
      const copy = { ...prev };
      delete copy[order.orderId];
      return copy;
    });
    try {
      const res = await fetch(`/api/v1/orders/${encodeURIComponent(order.orderId)}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          price: parsedPrice,
          lots: parsedLots,
        }),
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      const result = await res.json();
      setDrafts((prev) => ({
        ...prev,
        [order.orderId]: {
          price: Number(result.price ?? parsedPrice).toFixed(2),
          lots: parsedLots,
          dirty: false,
        },
      }));
      setFeedbackById((prev) => ({
        ...prev,
        [order.orderId]: {
          type: 'ok',
          text:
            result.status === 'COMPLETE'
              ? `Filled @ ${formatPrice(Number(result.price ?? parsedPrice))}`
              : `Updated to ${formatPrice(Number(result.price ?? parsedPrice))}`,
        },
      }));
      await onRefresh();
    } catch (err) {
      setFeedbackById((prev) => ({
        ...prev,
        [order.orderId]: {
          type: 'danger',
          text: err instanceof Error ? err.message : 'Failed to update order',
        },
      }));
    } finally {
      setSubmittingId(null);
    }
  };

  const handleCancelOrder = async (orderId: string) => {
    setSubmittingId(orderId);
    try {
      const res = await fetch(`/api/v1/orders/${encodeURIComponent(orderId)}`, {
        method: 'DELETE',
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      setConfirmCancelId(null);
      await onRefresh();
    } catch (err) {
      setFeedbackById((prev) => ({
        ...prev,
        [orderId]: {
          type: 'danger',
          text: err instanceof Error ? err.message : 'Cancel failed',
        },
      }));
    } finally {
      setSubmittingId(null);
    }
  };

  const handleChaseOrder = async (order: OpenOrderDepthView) => {
    setSubmittingId(order.orderId);
    setFeedbackById((prev) => {
      const copy = { ...prev };
      delete copy[order.orderId];
      return copy;
    });
    try {
      const res = await fetch(`/api/v1/orders/${encodeURIComponent(order.orderId)}/chase`, {
        method: 'POST',
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      setFeedbackById((prev) => ({
        ...prev,
        [order.orderId]: { type: 'ok', text: 'Chasing via Smart Limit Chaser...' },
      }));
      await onRefresh();
    } catch (err) {
      setFeedbackById((prev) => ({
        ...prev,
        [order.orderId]: {
          type: 'danger',
          text: err instanceof Error ? err.message : 'Chase Now failed',
        },
      }));
    } finally {
      setSubmittingId(null);
    }
  };

  const handleManualRefresh = async () => {
    setRefreshing(true);
    try {
      await onRefresh();
    } finally {
      setRefreshing(false);
    }
  };

  return (
    <section className="orders-page" aria-label="Open Orders & Manual Modify">
      <div className="section-header">
        <div className="risk-bar-title-group">
          <h2 className="section-title">Open Orders ({orders.length})</h2>
          <span className="summary-sub">
            Top 3 depth levels · LIMIT-only · Click any Bid/Offer price or ↻ to sync latest Bid
          </span>
        </div>

        <button
          type="button"
          className="btn"
          disabled={refreshing}
          onClick={handleManualRefresh}
        >
          {refreshing ? 'Refreshing...' : 'Refresh'}
        </button>
      </div>

      {orders.length === 0 ? (
        <div className="empty-box">
          No open working orders right now. Resting limit orders from Order Basket or your broker will
          appear here with live 5-level depth for manual price/lot updates.
        </div>
      ) : (
        <div className="orders-card-list">
          {orders.map((order) => {
            const isBuy = order.side === 'BUY';
            const draft = drafts[order.orderId] ?? {
              price: order.price.toFixed(2),
              lots: order.lots,
              dirty: false,
            };
            const feedback = feedbackById[order.orderId];
            const isBusy = submittingId === order.orderId;
            const visibleBids = order.bids.slice(0, 3);
            const visibleAsks = order.asks.slice(0, 3);
            const totalVisibleBidLots = visibleBids.reduce((sum, b) => sum + b.lots, 0);
            const totalVisibleAskLots = visibleAsks.reduce((sum, a) => sum + a.lots, 0);
            const rows = [0, 1, 2];

            return (
              <article key={order.orderId} className="order-depth-card">
                <div className={`order-card-head ${isBuy ? 'buy' : 'sell'}`}>
                  <div className="order-card-title-group">
                    <span className={`order-side-badge ${isBuy ? 'buy' : 'sell'}`}>
                      {order.side}
                    </span>
                    <strong className="order-card-title">{formatInstrumentTitle(order)}</strong>
                    <span className={`product-tag ${order.product}`}>{order.product}</span>
                    <span
                      className={`status-tag ${
                        order.source === 'SAFE_EXIT'
                          ? 'danger'
                          : order.source === 'BUCKET' || order.source === 'CHASER'
                            ? 'warn'
                            : 'ok'
                      }`}
                    >
                      {order.source === 'SAFE_EXIT'
                        ? 'SAFE EXIT'
                        : order.source === 'CHASER'
                          ? 'CHASING'
                          : order.source === 'BUCKET' && order.bucketId
                            ? `BUCKET ${order.bucketId}`
                            : 'BROKER ORDER'}
                    </span>
                    <span className="order-card-meta num">
                      {order.tradingSymbol} · {order.orderId} · {order.filledQty}/{order.quantity} qty
                    </span>
                  </div>

                  <div className="order-card-head-actions">
                    {confirmCancelId === order.orderId ? (
                      <div style={{ display: 'inline-flex', gap: 6 }}>
                        <button
                          type="button"
                          className="btn btn-danger"
                          disabled={isBusy}
                          onClick={() => handleCancelOrder(order.orderId)}
                        >
                          Confirm Cancel
                        </button>
                        <button
                          type="button"
                          className="btn"
                          disabled={isBusy}
                          onClick={() => setConfirmCancelId(null)}
                        >
                          Keep
                        </button>
                      </div>
                    ) : (
                      <button
                        type="button"
                        className="btn"
                        disabled={isBusy}
                        onClick={() => setConfirmCancelId(order.orderId)}
                      >
                        Cancel Order
                      </button>
                    )}
                  </div>
                </div>

                <div className="depth-book-wrap">
                  <table className="depth-book-table">
                    <thead>
                      <tr>
                        <th>ORDERS</th>
                        <th className="num-col">LOTS</th>
                        <th className="num-col">BIDS</th>
                        <th className="num-col">OFFERS</th>
                        <th className="num-col">LOTS</th>
                        <th className="num-col">ORDERS</th>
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
                                  onClick={() =>
                                    updateDraft(order.orderId, { price: bid.price.toFixed(2) })
                                  }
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
                                  onClick={() =>
                                    updateDraft(order.orderId, { price: ask.price.toFixed(2) })
                                  }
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
                        <td className="num-col num buy-qty">{totalVisibleBidLots}</td>
                        <td className="num-col buy-qty">TOTAL</td>
                        <td className="num-col sell-qty">TOTAL</td>
                        <td className="num-col num sell-qty">{totalVisibleAskLots}</td>
                        <td />
                      </tr>
                    </tfoot>
                  </table>
                </div>

                {feedback && (
                  <div
                    className={`kite-banner ${feedback.type === 'danger' ? 'danger' : 'warn'}`}
                    style={{ margin: '0 14px 8px' }}
                    role="status"
                  >
                    {feedback.text}
                  </div>
                )}

                <div className="order-card-controls">
                  <div className="order-radio-group">
                    <label
                      className="order-radio disabled"
                      title="Disabled: TradeGrid enforces LIMIT-only orders"
                    >
                      <input type="radio" name={`type-${order.orderId}`} disabled />
                      <span>Market</span>
                    </label>
                    <label className="order-radio">
                      <input type="radio" name={`type-${order.orderId}`} checked readOnly />
                      <span>Limit</span>
                    </label>
                  </div>

                  <div className="order-control-field">
                    <span className="summary-sub">Price</span>
                    <input
                      type="number"
                      step={order.tickSize || 0.05}
                      min={order.tickSize || 0.05}
                      className="basket-num-input num"
                      style={{ width: 98 }}
                      aria-label={`Price for ${order.orderId}`}
                      value={draft.price}
                      onChange={(e) => updateDraft(order.orderId, { price: e.target.value })}
                    />
                    <button
                      type="button"
                      className="sync-bid-btn"
                      title="Sync latest Bid price"
                      aria-label={`Sync latest Bid price for ${order.orderId}`}
                      onClick={() => handleSyncBid(order)}
                    >
                      ↻
                    </button>
                  </div>

                  <div className="order-control-field">
                    <span className="summary-sub">Lots</span>
                    <input
                      type="number"
                      min={1}
                      max={order.maxLotsPerOrder}
                      className="basket-num-input num"
                      style={{ width: 70 }}
                      aria-label={`Lots for ${order.orderId}`}
                      value={draft.lots}
                      onChange={(e) =>
                        updateDraft(order.orderId, { lots: Number(e.target.value) })
                      }
                    />
                  </div>

                  <div style={{ marginLeft: 'auto', display: 'inline-flex', gap: 8 }}>
                    {order.source !== 'SAFE_EXIT' && order.source !== 'CHASER' && (
                      <button
                        type="button"
                        className="btn btn-orange"
                        disabled={isBusy}
                        onClick={() => handleChaseOrder(order)}
                      >
                        Chase Now
                      </button>
                    )}
                    <button
                      type="button"
                      className={`btn ${isBuy ? 'btn-blue' : 'btn-danger'}`}
                      disabled={isBusy}
                      onClick={() => handleModifyOrder(order)}
                    >
                      {isBusy ? 'Updating...' : 'Update Order'}
                    </button>
                  </div>
                </div>
              </article>
            );
          })}
        </div>
      )}

      <EntryBucketPanel
        buckets={buckets}
        openPositions={openPositions}
        onUpdated={() => void onRefresh()}
      />
    </section>
  );
}
