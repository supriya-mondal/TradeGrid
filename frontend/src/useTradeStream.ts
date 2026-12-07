import { useCallback, useEffect, useRef, useState } from 'react';
import type {
  AuditEvent,
  DashboardSnapshotResponse,
  EntryBucketSnapshot,
  IndexQuote,
  LiveDepthSnapshot,
  MtmSnapshot,
  RiskStatusSnapshot,
  SafeExitRunSnapshot,
} from './types';

interface StreamEnvelope {
  type:
    | 'MTM_SNAPSHOT'
    | 'AUDIT_EVENT'
    | 'AUDIT_CLEARED'
    | 'SAFE_EXIT_UPDATE'
    | 'SAFE_EXIT_CLEARED'
    | 'RISK_UPDATE'
    | 'BUCKET_UPDATE'
    | 'BUCKETS_SYNC'
    | 'INDEX_QUOTES'
    | 'DEPTH_UPDATES'
    | 'ORDERS_CHANGED';
  payload: unknown;
}

function indexQuotesEqual(a: IndexQuote[], b: IndexQuote[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (
      a[i].symbol !== b[i].symbol ||
      a[i].lastPrice !== b[i].lastPrice ||
      a[i].change !== b[i].change ||
      a[i].changePct !== b[i].changePct
    ) {
      return false;
    }
  }
  return true;
}

function closedLiveMtmEqual(a: MtmSnapshot | null, b: MtmSnapshot): boolean {
  if (!a) return false;
  if (
    a.feedSource !== 'LIVE_FEED' ||
    a.marketOpen ||
    b.feedSource !== 'LIVE_FEED' ||
    b.marketOpen
  ) {
    return false;
  }
  return (
    a.mode === b.mode &&
    a.brokerConnected === b.brokerConnected &&
    a.kiteConnected === b.kiteConnected &&
    a.sessionStatus === b.sessionStatus &&
    a.totalRealMtm === b.totalRealMtm &&
    a.totalRealizedPnl === b.totalRealizedPnl &&
    JSON.stringify(a.feedHealth) === JSON.stringify(b.feedHealth) &&
    JSON.stringify(a.positions) === JSON.stringify(b.positions) &&
    JSON.stringify(a.closedPositions) === JSON.stringify(b.closedPositions)
  );
}

export function useTradeStream() {
  const [mtm, setMtm] = useState<MtmSnapshot | null>(null);
  const [auditEvents, setAuditEvents] = useState<AuditEvent[]>([]);
  const [safeExitRun, setSafeExitRun] = useState<SafeExitRunSnapshot | null>(null);
  const [riskStatus, setRiskStatus] = useState<RiskStatusSnapshot | null>(null);
  const [buckets, setBuckets] = useState<EntryBucketSnapshot[]>([]);
  const [indices, setIndices] = useState<IndexQuote[]>([]);
  const [wsConnected, setWsConnected] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const retryCount = useRef(0);
  const depthSubscribersRef = useRef<Set<(updates: LiveDepthSnapshot[]) => void>>(new Set());
  const ordersChangedSubscribersRef = useRef<Set<() => void>>(new Set());

  const subscribeDepth = useCallback((listener: (updates: LiveDepthSnapshot[]) => void) => {
    depthSubscribersRef.current.add(listener);
    return () => {
      depthSubscribersRef.current.delete(listener);
    };
  }, []);

  const subscribeOrdersChanged = useCallback((listener: () => void) => {
    ordersChangedSubscribersRef.current.add(listener);
    return () => {
      ordersChangedSubscribersRef.current.delete(listener);
    };
  }, []);

  const fetchSnapshot = useCallback(async () => {
    try {
      const res = await fetch('/api/v1/dashboard/snapshot');
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data: DashboardSnapshotResponse = await res.json();
      setMtm(data.mtm);
      setAuditEvents(data.auditEvents);
      setSafeExitRun(data.safeExitRun ?? null);
      setRiskStatus(data.riskStatus ?? null);
      setBuckets(data.buckets ?? []);
      setIndices(data.indices ?? []);
      setError(null);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to load dashboard');
    }
  }, []);

  useEffect(() => {
    fetchSnapshot();

    let ws: WebSocket | null = null;
    let reconnectTimer: number | null = null;
    let disposed = false;

    const connect = () => {
      if (disposed) return;
      const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
      const wsUrl = `${protocol}//${window.location.host}/ws/stream`;
      ws = new WebSocket(wsUrl);

      ws.onopen = () => {
        retryCount.current = 0;
        setWsConnected(true);
      };

      ws.onmessage = (event) => {
        try {
          const msg: StreamEnvelope = JSON.parse(event.data);
          if (msg.type === 'MTM_SNAPSHOT') {
            const incoming = msg.payload as MtmSnapshot;
            setMtm((prev) => (closedLiveMtmEqual(prev, incoming) ? prev : incoming));
          } else if (msg.type === 'AUDIT_EVENT') {
            const incoming = msg.payload as AuditEvent;
            setAuditEvents((prev) => {
              if (prev.some((e) => e.id === incoming.id && incoming.id !== 0)) {
                return prev;
              }
              return [incoming, ...prev].slice(0, 100);
            });
          } else if (msg.type === 'AUDIT_CLEARED') {
            setAuditEvents([]);
          } else if (msg.type === 'SAFE_EXIT_UPDATE') {
            setSafeExitRun(msg.payload as SafeExitRunSnapshot);
          } else if (msg.type === 'SAFE_EXIT_CLEARED') {
            setSafeExitRun(null);
          } else if (msg.type === 'RISK_UPDATE') {
            const incoming = msg.payload as RiskStatusSnapshot;
            setRiskStatus((prev) =>
              prev && JSON.stringify(prev) === JSON.stringify(incoming) ? prev : incoming,
            );
          } else if (msg.type === 'BUCKET_UPDATE') {
            const incoming = msg.payload as EntryBucketSnapshot;
            setBuckets((prev) => {
              const idx = prev.findIndex((b) => b.bucketId === incoming.bucketId);
              if (idx >= 0) {
                const copy = [...prev];
                copy[idx] = incoming;
                return copy;
              }
              return [incoming, ...prev];
            });
          } else if (msg.type === 'BUCKETS_SYNC') {
            setBuckets((msg.payload as EntryBucketSnapshot[]) ?? []);
          } else if (msg.type === 'INDEX_QUOTES') {
            const incoming = (msg.payload as IndexQuote[]) ?? [];
            setIndices((prev) => (indexQuotesEqual(prev, incoming) ? prev : incoming));
          } else if (msg.type === 'DEPTH_UPDATES') {
            const updates = (msg.payload as LiveDepthSnapshot[]) ?? [];
            if (updates.length > 0) {
              depthSubscribersRef.current.forEach((cb) => cb(updates));
            }
          } else if (msg.type === 'ORDERS_CHANGED') {
            ordersChangedSubscribersRef.current.forEach((cb) => cb());
          }
        } catch {
          // ignore malformed frame
        }
      };

      ws.onclose = () => {
        setWsConnected(false);
        if (!disposed) {
          const delay = Math.min(8000, 500 * Math.pow(1.6, retryCount.current));
          retryCount.current += 1;
          reconnectTimer = window.setTimeout(connect, delay);
        }
      };

      ws.onerror = () => {
        ws?.close();
      };
    };

    connect();

    return () => {
      disposed = true;
      if (reconnectTimer !== null) {
        window.clearTimeout(reconnectTimer);
      }
      ws?.close();
    };
  }, [fetchSnapshot]);

  const clearSafeExitRun = useCallback(() => setSafeExitRun(null), []);

  return {
    mtm,
    auditEvents,
    safeExitRun,
    riskStatus,
    buckets,
    indices,
    wsConnected,
    error,
    refresh: fetchSnapshot,
    clearSafeExitRun,
    subscribeDepth,
    subscribeOrdersChanged,
  };
}
