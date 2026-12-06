import { useCallback, useEffect, useRef, useState } from 'react';
import { ChaserSettingsDrawer } from './components/ChaserSettingsDrawer';
import { EntryBucketPanel } from './components/EntryBucketPanel';
import { FeedStaleBanner } from './components/FeedStaleBanner';
import { IndexTickerStrip } from './components/IndexTickerStrip';
import { KiteAuthModal } from './components/KiteAuthModal';
import { KpiStrip } from './components/KpiStrip';
import { LiveStatusLog } from './components/LiveStatusLog';
import { OrdersPage } from './components/OrdersPage';
import { PaperSeedModal } from './components/PaperSeedModal';
import { PositionsTable } from './components/PositionsTable';
import { RecoveryBanner } from './components/RecoveryBanner';
import { RiskControlBar } from './components/RiskControlBar';
import { SafeExitProgressBanner } from './components/SafeExitProgressBanner';
import { StuckShortAlarmModal } from './components/StuckShortAlarmModal';
import { TopBar } from './components/TopBar';
import type { ActivePage, ChaserConfig, ExitSequenceMode, FeedSource, OpenOrderDepthView } from './types';
import { useTradeStream } from './useTradeStream';

interface AuthNotice {
  type: 'success' | 'danger';
  text: string;
}

export default function App() {
  const { mtm, auditEvents, safeExitRun, riskStatus, buckets, indices, wsConnected, error, refresh, clearSafeExitRun } =
    useTradeStream();
  const [kiteModalOpen, setKiteModalOpen] = useState(false);
  const [paperModalOpen, setPaperModalOpen] = useState(false);
  const [chaserSettingsOpen, setChaserSettingsOpen] = useState(false);
  const [activePage, setActivePage] = useState<ActivePage>('POSITIONS');
  const [openOrders, setOpenOrders] = useState<OpenOrderDepthView[]>([]);
  const [sequenceMode, setSequenceMode] = useState<ExitSequenceMode>('ALL_SHORTS_THEN_ALL_LONGS');
  const [batchLots, setBatchLots] = useState(5);
  const [oneClickExit, setOneClickExit] = useState(false);
  const [authNotice, setAuthNotice] = useState<AuthNotice | null>(null);
  const [theme, setTheme] = useState<'light' | 'dark'>(() => {
    return localStorage.getItem('tradegrid-theme') === 'dark' ? 'dark' : 'light';
  });

  useEffect(() => {
    document.documentElement.dataset.theme = theme;
    localStorage.setItem('tradegrid-theme', theme);
  }, [theme]);

  useEffect(() => {
    fetch('/api/v1/settings/chaser')
      .then((res) => (res.ok ? res.json() : null))
      .then((cfg: ChaserConfig | null) => {
        if (cfg) {
          setSequenceMode(cfg.defaultSequenceMode);
          setBatchLots(cfg.defaultBatchLots);
        }
      })
      .catch(() => {});
  }, []);

  const ordersSyncInFlight = useRef(false);
  const ordersSyncPending = useRef(false);

  const fetchOpenOrders = useCallback(async () => {
    if (ordersSyncInFlight.current) {
      ordersSyncPending.current = true;
      return;
    }
    ordersSyncInFlight.current = true;
    try {
      const res = await fetch('/api/v1/orders/open');
      if (!res.ok) return;
      const data: OpenOrderDepthView[] = await res.json();
      setOpenOrders(Array.isArray(data) ? data : []);
    } catch {
      // ignore transient errors
    } finally {
      ordersSyncInFlight.current = false;
      if (ordersSyncPending.current) {
        ordersSyncPending.current = false;
        void fetchOpenOrders();
      }
    }
  }, []);

  const exitActive = Boolean(
    safeExitRun &&
      safeExitRun.state !== 'IDLE' &&
      safeExitRun.state !== 'COMPLETED' &&
      safeExitRun.state !== 'HALTED_STUCK_SHORT' &&
      safeExitRun.state !== 'CANCELLED',
  );
  const anyBucketChasing = buckets.some((b) => b.status === 'RUNNING');

  // Sync on initial load, reload, WS reconnect, mode/auth change, or bucket/exit updates
  useEffect(() => {
    void fetchOpenOrders();
  }, [fetchOpenOrders, wsConnected, mtm?.mode, mtm?.kiteConnected, buckets, safeExitRun]);

  // Immediate sync when opening the Orders page + periodic polling
  useEffect(() => {
    void fetchOpenOrders();
    const intervalMs =
      activePage === 'ORDERS' && (exitActive || anyBucketChasing)
        ? 500
        : activePage === 'ORDERS'
          ? 2000
          : 5000;
    const timer = window.setInterval(() => {
      void fetchOpenOrders();
    }, intervalMs);
    return () => window.clearInterval(timer);
  }, [activePage, exitActive, anyBucketChasing, fetchOpenOrders]);

  // Immediate sync when returning to the browser tab (e.g. after placing/cancelling on Kite app)
  useEffect(() => {
    const onFocusOrVisible = () => {
      if (document.visibilityState === 'visible') {
        void fetchOpenOrders();
      }
    };
    window.addEventListener('focus', onFocusOrVisible);
    document.addEventListener('visibilitychange', onFocusOrVisible);
    return () => {
      window.removeEventListener('focus', onFocusOrVisible);
      document.removeEventListener('visibilitychange', onFocusOrVisible);
    };
  }, [fetchOpenOrders]);

  useEffect(() => {
    const params = new URLSearchParams(window.location.search);
    const kiteAuth = params.get('kite_auth');
    const requestToken = params.get('request_token');
    const status = params.get('status');

    if (kiteAuth === 'success') {
      const user = params.get('user') || 'Broker User';
      setAuthNotice({
        type: 'success',
        text: `Broker authenticated for ${user}. Encrypted daily token saved.`,
      });
      window.history.replaceState({}, '', window.location.pathname);
      refresh();
    } else if (kiteAuth === 'error') {
      const reason = params.get('reason') || 'Authentication failed';
      setAuthNotice({ type: 'danger', text: `Broker login failed: ${reason}` });
      window.history.replaceState({}, '', window.location.pathname);
    } else if (requestToken && status === 'success') {
      window.history.replaceState({}, '', window.location.pathname);
      fetch('/api/v1/broker/auth/kite/exchange', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ requestToken, switchToLive: false }),
      })
        .then(async (res) => {
          if (!res.ok) {
            const body = await res.json().catch(() => ({}));
            throw new Error(body.error || `HTTP ${res.status}`);
          }
          const data = await res.json();
          setAuthNotice({
            type: 'success',
            text: `Broker authenticated for ${data.userId}. Encrypted daily token saved.`,
          });
          refresh();
        })
        .catch((err) => {
          setAuthNotice({
            type: 'danger',
            text: `Broker token exchange failed: ${err instanceof Error ? err.message : 'Unknown error'}`,
          });
        });
    }
  }, [refresh]);

  const handleResumeSession = async () => {
    await fetch('/api/v1/session/resume', { method: 'POST' });
    refresh();
  };

  const handleSwitchMode = async (mode: 'PAPER' | 'LIVE') => {
    const res = await fetch('/api/v1/session/mode', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode }),
    });
    if (!res.ok) {
      const body = await res.json().catch(() => ({}));
      setAuthNotice({
        type: 'danger',
        text: body.error || `Could not switch trading mode to ${mode}`,
      });
      return;
    }
    refresh();
    void fetchOpenOrders();
  };

  const handleSwitchFeed = async (feedSource: FeedSource) => {
    const res = await fetch('/api/v1/session/feed', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ feedSource }),
    });
    if (!res.ok) {
      const body = await res.json().catch(() => ({}));
      setAuthNotice({
        type: 'danger',
        text: body.error || `Could not switch feed source to ${feedSource}`,
      });
      return;
    }
    refresh();
    void fetchOpenOrders();
  };

  const handleExitAll = async () => {
    await fetch('/api/v1/exit/all', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        mode: 'GRACEFUL',
        sequenceMode,
        batchLots,
      }),
    });
    refresh();
  };

  const handleEmergencyExitAll = async () => {
    await fetch('/api/v1/exit/all', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        mode: 'EMERGENCY',
        sequenceMode,
        batchLots,
      }),
    });
    refresh();
  };

  const handleAggressiveFill = async (chaserId: string) => {
    await fetch(`/api/v1/chaser/${encodeURIComponent(chaserId)}/aggressive-fill`, {
      method: 'POST',
    });
  };

  const handleToggleExclude = async (
    symbol: string,
    excluded: boolean,
    allowNakedOverride?: boolean,
  ) => {
    await fetch(`/api/v1/positions/${encodeURIComponent(symbol)}/exclude`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        excluded,
        allowNakedOverride: allowNakedOverride ?? null,
      }),
    });
    refresh();
  };

  const handleAutoLockHedge = async (symbol: string) => {
    await fetch(`/api/v1/positions/${encodeURIComponent(symbol)}/auto-lock-hedge`, {
      method: 'POST',
    });
    refresh();
  };

  const handleClearAuditLogs = async () => {
    await fetch('/api/v1/dashboard/audit-events', { method: 'DELETE' });
    refresh();
  };

  const handleClearPaperHistory = async () => {
    await fetch('/api/v1/paper/history', { method: 'DELETE' });
    refresh();
    void fetchOpenOrders();
  };

  const handleSyncPositions = async () => {
    await fetch('/api/v1/dashboard/refresh', { method: 'POST' });
    await Promise.all([refresh(), fetchOpenOrders()]);
  };

  const handleExitPosition = async (symbol: string) => {
    await fetch(`/api/v1/exit/position/${encodeURIComponent(symbol)}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode: 'GRACEFUL' }),
    });
    refresh();
  };

  const handleAbortSafeExit = async () => {
    await fetch('/api/v1/exit/abort', { method: 'POST' });
    refresh();
    void fetchOpenOrders();
  };

  const handleDismissSafeExit = async (runId: string) => {
    clearSafeExitRun();
    try {
      await fetch(`/api/v1/exit/latest?runId=${encodeURIComponent(runId)}`, {
        method: 'DELETE',
      });
    } catch {
      // ignore transient errors; localStorage fallback keeps it dismissed
    }
  };

  const hasOpenPositions = (mtm?.positions ?? []).some((p) => p.netQty !== 0);

  return (
    <>
      <TopBar
        mtm={mtm}
        wsConnected={wsConnected}
        theme={theme}
        activePage={activePage}
        openOrdersCount={openOrders.length}
        sequenceMode={sequenceMode}
        hasOpenPositions={hasOpenPositions}
        exitActive={exitActive}
        oneClickExit={oneClickExit}
        onSelectPage={setActivePage}
        onChangeSequenceMode={setSequenceMode}
        onToggleOneClickExit={setOneClickExit}
        onTriggerSafeExit={handleExitAll}
        onOpenChaserSettings={() => setChaserSettingsOpen(true)}
        onToggleTheme={() => setTheme((prev) => (prev === 'light' ? 'dark' : 'light'))}
        onOpenPaperSim={() => setPaperModalOpen(true)}
        onOpenKiteAuth={() => setKiteModalOpen(true)}
        onSwitchMode={handleSwitchMode}
        onSwitchFeed={handleSwitchFeed}
      />

      <IndexTickerStrip indices={indices} />

      <div className="kite-container">
        {mtm && mtm.feedSource === 'LIVE_FEED' && !mtm.marketOpen && (
          <div className="kite-banner warn" role="status">
            <div>
              <strong>Market Closed:</strong> Live Kite market feed runs{' '}
              <strong>Mon–Fri, 9:15 AM – 3:45 PM IST</strong>.
              {!mtm.kiteConnected && ' Connect Broker Auth for live market hours.'}
            </div>
            {mtm.mode === 'PAPER' && (
              <button
                type="button"
                className="btn btn-blue"
                onClick={() => handleSwitchFeed('SIMULATOR')}
              >
                Switch to Simulator
              </button>
            )}
          </div>
        )}

        {authNotice && (
          <div className={`kite-banner ${authNotice.type === 'success' ? 'warn' : 'danger'}`} role="status">
            <span>{authNotice.text}</span>
            <button type="button" className="btn" onClick={() => setAuthNotice(null)}>
              Dismiss
            </button>
          </div>
        )}

        {error && (
          <div className="kite-banner danger" role="alert">
            Backend connection error: {error}
          </div>
        )}

        {mtm?.sessionStatus === 'RECOVERY_PAUSED' && (
          <RecoveryBanner onResume={handleResumeSession} />
        )}

        {mtm && !(mtm.feedSource === 'LIVE_FEED' && !mtm.marketOpen) && (
          <FeedStaleBanner feedHealth={mtm.feedHealth} />
        )}

        <SafeExitProgressBanner
          run={safeExitRun}
          onAggressiveFill={handleAggressiveFill}
          onAbort={handleAbortSafeExit}
          onDismiss={handleDismissSafeExit}
        />

        {activePage === 'ORDERS' ? (
          <OrdersPage
            orders={openOrders}
            buckets={buckets}
            openPositions={mtm?.positions ?? []}
            onRefresh={async () => {
              await fetchOpenOrders();
              refresh();
            }}
          />
        ) : (
          <>
            <RiskControlBar riskStatus={riskStatus} onUpdated={refresh} />

            <EntryBucketPanel
              buckets={buckets}
              openPositions={mtm?.positions ?? []}
              onUpdated={refresh}
            />

            <KpiStrip mtm={mtm} riskStatus={riskStatus} />

            <main className="kite-workspace">
              <PositionsTable
                positions={mtm?.positions ?? []}
                closedPositions={mtm?.closedPositions ?? []}
                totalRealMtm={mtm?.totalRealMtm ?? 0}
                totalRealizedPnl={mtm?.totalRealizedPnl ?? 0}
                isPaperMode={(mtm?.mode ?? 'PAPER') === 'PAPER'}
                exitActive={exitActive}
                riskStatus={riskStatus}
                onToggleExclude={handleToggleExclude}
                onAutoLockHedge={handleAutoLockHedge}
                onClearPaperHistory={handleClearPaperHistory}
                onSyncPositions={handleSyncPositions}
                onExitPosition={handleExitPosition}
              />
              <LiveStatusLog events={auditEvents} onClearAll={handleClearAuditLogs} />
            </main>
          </>
        )}
      </div>

      <PaperSeedModal
        open={paperModalOpen}
        onClose={() => setPaperModalOpen(false)}
        onUpdated={refresh}
      />

      <KiteAuthModal
        open={kiteModalOpen}
        onClose={() => setKiteModalOpen(false)}
        onUpdated={refresh}
      />

      <ChaserSettingsDrawer
        open={chaserSettingsOpen}
        onClose={() => setChaserSettingsOpen(false)}
        onSaved={(cfg) => {
          setSequenceMode(cfg.defaultSequenceMode);
          setBatchLots(cfg.defaultBatchLots);
        }}
      />

      <StuckShortAlarmModal run={safeExitRun} onAggressiveFill={handleEmergencyExitAll} />
    </>
  );
}
