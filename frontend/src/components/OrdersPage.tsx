import { memo, useCallback, useEffect, useRef, useState } from 'react';
import { formatPrice } from '../format';
import type {
  EntryBucketSnapshot,
  IndexQuote,
  LiveDepthLevel,
  LiveDepthSnapshot,
  ManagedPosition,
  OpenOrderDepthView,
  OrderDepthRow,
} from '../types';
import { EntryBucketPanel } from './EntryBucketPanel';

export interface OrderModifiedResult {
  price: number;
  quantity: number;
  lots: number;
  status: string;
  statusMessage?: string;
}

interface OrdersPageProps {
  orders: OpenOrderDepthView[];
  buckets: EntryBucketSnapshot[];
  openPositions: ManagedPosition[];
  indices?: IndexQuote[];
  kiteConnected?: boolean;
  liveMarketClosed?: boolean;
  subscribeDepth: (listener: (updates: LiveDepthSnapshot[]) => void) => () => void;
  onOrderModified: (orderId: string, updated: OrderModifiedResult) => void;
  onOrderCancelled: (orderId: string) => void;
  onRefresh: () => Promise<void>;
}

interface InlineStatus {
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

function mapLiveLevels(levels: LiveDepthLevel[] | undefined, lotSize: number): OrderDepthRow[] {
  if (!levels || levels.length === 0) return [];
  const safeLot = Math.max(1, lotSize);
  return levels.slice(0, 3).map((l) => ({
    price: l.price,
    quantity: l.quantity,
    lots: Math.max(0, Math.round(l.quantity / safeLot)),
    orders: l.orders,
  }));
}

interface OrderDepthCardProps {
  order: OpenOrderDepthView;
  liveDepth?: LiveDepthSnapshot;
  onOrderModified: (orderId: string, updated: OrderModifiedResult) => void;
  onOrderCancelled: (orderId: string) => void;
  onRefresh: () => Promise<void>;
}

const OrderDepthCard = memo(function OrderDepthCard({
  order,
  liveDepth,
  onOrderModified,
  onOrderCancelled,
  onRefresh,
}: OrderDepthCardProps) {
  const [price, setPrice] = useState(() => order.price.toFixed(2));
  const [lots, setLots] = useState(() => order.lots);
  const [dirty, setDirty] = useState(false);
  const [confirmCancel, setConfirmCancel] = useState(false);
  const [updating, setUpdating] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [chasing, setChasing] = useState(false);
  const [inlineStatus, setInlineStatus] = useState<InlineStatus | null>(null);
  const committedUntilRef = useRef<number>(0);
  const priceFocusedRef = useRef(false);
  const lotsFocusedRef = useRef(false);

  useEffect(() => {
    if (!dirty && Date.now() >= committedUntilRef.current) {
      if (!priceFocusedRef.current && order.price > 0) {
        const nextPriceStr = order.price.toFixed(2);
        setPrice((prev) => (prev === nextPriceStr ? prev : nextPriceStr));
      }
      if (!lotsFocusedRef.current && order.lots > 0) {
        setLots((prev) => (prev === order.lots ? prev : order.lots));
      }
    }
  }, [order.price, order.lots, dirty]);

  useEffect(() => {
    if (!inlineStatus) return;
    const timer = window.setTimeout(() => setInlineStatus(null), 2500);
    return () => window.clearTimeout(timer);
  }, [inlineStatus]);

  const isBuy = order.side === 'BUY';
  const visibleBids = liveDepth ? mapLiveLevels(liveDepth.bids, order.lotSize) : order.bids.slice(0, 3);
  const visibleAsks = liveDepth ? mapLiveLevels(liveDepth.asks, order.lotSize) : order.asks.slice(0, 3);
  const totalVisibleBidLots = visibleBids.reduce((sum, b) => sum + b.lots, 0);
  const totalVisibleAskLots = visibleAsks.reduce((sum, a) => sum + a.lots, 0);
  const bestBid = visibleBids[0]?.price ?? order.bestBid;
  const ltp = liveDepth ? liveDepth.ltp : order.ltp;
  const rows = [0, 1, 2];

  const handleSyncBid = () => {
    const target = bestBid ?? ltp;
    if (target == null || target <= 0) {
      setInlineStatus({ type: 'danger', text: 'No live Bid quote yet' });
      return;
    }
    setPrice(target.toFixed(2));
    setDirty(true);
    setInlineStatus(null);
  };

  const handleModifyOrder = async () => {
    const parsedPrice = Number(price);
    const parsedLots = Number(lots);
    if (!Number.isFinite(parsedPrice) || parsedPrice <= 0) {
      setInlineStatus({ type: 'danger', text: 'Enter price > 0' });
      return;
    }
    if (!Number.isFinite(parsedLots) || parsedLots < 1) {
      setInlineStatus({ type: 'danger', text: 'Lots must be >= 1' });
      return;
    }

    setUpdating(true);
    setInlineStatus(null);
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
      const nextPrice = Number(result.price ?? parsedPrice);
      const nextQty = Number(result.quantity ?? parsedLots * Math.max(1, order.lotSize));
      const nextLots = Number(result.lots ?? parsedLots);
      const nextStatus = String(result.status ?? order.status);

      committedUntilRef.current = Date.now() + 2000;
      setPrice(nextPrice.toFixed(2));
      setLots(nextLots);
      setDirty(false);
      setInlineStatus({
        type: 'ok',
        text:
          nextStatus === 'COMPLETE'
            ? `Filled @ ${formatPrice(nextPrice)}`
            : `Updated @ ${formatPrice(nextPrice)}`,
      });
      onOrderModified(order.orderId, {
        price: nextPrice,
        quantity: nextQty,
        lots: nextLots,
        status: nextStatus,
        statusMessage: result.statusMessage,
      });
    } catch (err) {
      setInlineStatus({
        type: 'danger',
        text: err instanceof Error ? err.message : 'Update failed',
      });
    } finally {
      setUpdating(false);
    }
  };

  const handleCancelOrder = async () => {
    setCancelling(true);
    setInlineStatus(null);
    try {
      const res = await fetch(`/api/v1/orders/${encodeURIComponent(order.orderId)}`, {
        method: 'DELETE',
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      setConfirmCancel(false);
      onOrderCancelled(order.orderId);
    } catch (err) {
      setInlineStatus({
        type: 'danger',
        text: err instanceof Error ? err.message : 'Cancel failed',
      });
      setCancelling(false);
    }
  };

  const handleChaseOrder = async () => {
    setChasing(true);
    setInlineStatus(null);
    try {
      const res = await fetch(`/api/v1/orders/${encodeURIComponent(order.orderId)}/chase`, {
        method: 'POST',
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      setInlineStatus({ type: 'ok', text: 'Chasing...' });
      await onRefresh();
    } catch (err) {
      setInlineStatus({
        type: 'danger',
        text: err instanceof Error ? err.message : 'Chase Now failed',
      });
    } finally {
      setChasing(false);
    }
  };

  return (
    <article className="order-depth-card">
      <div className={`order-card-head ${isBuy ? 'buy' : 'sell'}`}>
        <div className="order-card-title-group">
          <span className={`order-side-badge ${isBuy ? 'buy' : 'sell'}`}>{order.side}</span>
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
          {confirmCancel ? (
            <div style={{ display: 'inline-flex', gap: 6 }}>
              <button
                type="button"
                className="btn btn-danger"
                disabled={cancelling}
                onClick={handleCancelOrder}
              >
                {cancelling ? 'Cancelling...' : 'Confirm Cancel'}
              </button>
              <button
                type="button"
                className="btn"
                disabled={cancelling}
                onClick={() => setConfirmCancel(false)}
              >
                Keep
              </button>
            </div>
          ) : (
            <button
              type="button"
              className="btn"
              disabled={cancelling}
              onClick={() => setConfirmCancel(true)}
            >
              {cancelling ? 'Cancelling...' : 'Cancel Order'}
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
                        onClick={() => {
                          setPrice(bid.price.toFixed(2));
                          setDirty(true);
                        }}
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
                        onClick={() => {
                          setPrice(ask.price.toFixed(2));
                          setDirty(true);
                        }}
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
            value={price}
            onFocus={() => {
              priceFocusedRef.current = true;
            }}
            onBlur={() => {
              priceFocusedRef.current = false;
            }}
            onChange={(e) => {
              setPrice(e.target.value);
              setDirty(true);
            }}
          />
          <button
            type="button"
            className="sync-bid-btn"
            title="Sync latest Bid price"
            aria-label={`Sync latest Bid price for ${order.orderId}`}
            onClick={handleSyncBid}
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
            value={lots}
            onFocus={() => {
              lotsFocusedRef.current = true;
            }}
            onBlur={() => {
              lotsFocusedRef.current = false;
            }}
            onChange={(e) => {
              setLots(Number(e.target.value));
              setDirty(true);
            }}
          />
        </div>

        {inlineStatus && (
          <span className={`order-inline-status ${inlineStatus.type}`} role="status">
            {inlineStatus.text}
          </span>
        )}

        <div style={{ marginLeft: 'auto', display: 'inline-flex', gap: 8 }}>
          {order.source !== 'SAFE_EXIT' && order.source !== 'CHASER' && (
            <button
              type="button"
              className="btn btn-orange"
              disabled={chasing || cancelling}
              onClick={handleChaseOrder}
            >
              {chasing ? 'Chasing...' : 'Chase Now'}
            </button>
          )}
          <button
            type="button"
            className={`btn ${isBuy ? 'btn-blue' : 'btn-danger'}`}
            disabled={updating || cancelling}
            onClick={handleModifyOrder}
          >
            {updating ? 'Updating...' : 'Update Order'}
          </button>
        </div>
      </div>
    </article>
  );
});

export function OrdersPage({
  orders,
  buckets,
  openPositions,
  indices,
  kiteConnected = false,
  liveMarketClosed = false,
  subscribeDepth,
  onOrderModified,
  onOrderCancelled,
  onRefresh,
}: OrdersPageProps) {
  const [liveDepthBySymbol, setLiveDepthBySymbol] = useState<Record<string, LiveDepthSnapshot>>({});
  const [refreshing, setRefreshing] = useState(false);

  useEffect(() => {
    return subscribeDepth((updates) => {
      setLiveDepthBySymbol((prev) => {
        let next: Record<string, LiveDepthSnapshot> | null = null;
        for (const snap of updates) {
          if (!snap.tradingSymbol) continue;
          const existing = prev[snap.tradingSymbol];
          const merged: LiveDepthSnapshot =
            existing && snap.bids.length === 0 && snap.asks.length === 0
              ? {
                  ...snap,
                  bids: existing.bids,
                  asks: existing.asks,
                }
              : snap;
          if (
            existing &&
            existing.ltp === merged.ltp &&
            JSON.stringify(existing.bids.slice(0, 3)) === JSON.stringify(merged.bids.slice(0, 3)) &&
            JSON.stringify(existing.asks.slice(0, 3)) === JSON.stringify(merged.asks.slice(0, 3))
          ) {
            continue;
          }
          if (!next) {
            next = { ...prev };
          }
          next[snap.tradingSymbol] = merged;
        }
        return next ?? prev;
      });
    });
  }, [subscribeDepth]);

  const handleBucketUpdated = useCallback(() => {
    void onRefresh();
  }, [onRefresh]);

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
          appear here with live depth for manual price/lot updates.
        </div>
      ) : (
        <div className="orders-card-list">
          {orders.map((order) => (
            <OrderDepthCard
              key={order.orderId}
              order={order}
              liveDepth={liveDepthBySymbol[order.tradingSymbol]}
              onOrderModified={onOrderModified}
              onOrderCancelled={onOrderCancelled}
              onRefresh={onRefresh}
            />
          ))}
        </div>
      )}

      <EntryBucketPanel
        buckets={buckets}
        openPositions={openPositions}
        indices={indices}
        kiteConnected={kiteConnected}
        liveMarketClosed={liveMarketClosed}
        subscribeDepth={subscribeDepth}
        onUpdated={handleBucketUpdated}
      />
    </section>
  );
}
