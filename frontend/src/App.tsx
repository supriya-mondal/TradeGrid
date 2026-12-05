import { useEffect, useState } from 'react';
import { ChaserSettingsDrawer } from './components/ChaserSettingsDrawer';
import { EntryBucketPanel } from './components/EntryBucketPanel';
import { FeedStaleBanner } from './components/FeedStaleBanner';
import { IndexTickerStrip } from './components/IndexTickerStrip';
import { KiteAuthModal } from './components/KiteAuthModal';
import { KpiStrip } from './components/KpiStrip';
import { LiveStatusLog } from './components/LiveStatusLog';
import { PaperSeedModal } from './components/PaperSeedModal';
import { PositionsTable } from './components/PositionsTable';
import { RecoveryBanner } from './components/RecoveryBanner';
import { RiskControlBar } from './components/RiskControlBar';
import { SafeExitProgressBanner } from './components/SafeExitProgressBanner';
import { StuckShortAlarmModal } from './components/StuckShortAlarmModal';
import { TopBar } from './components/TopBar';
import type { ChaserConfig, ExitSequenceMode } from './types';
import { useTradeStream } from './useTradeStream';

interface AuthNotice {
  type: 'success' | 'danger';
  text: string;
}

export default function App() {
  const { mtm, auditEvents, safeExitRun, riskStatus, buckets, indices, wsConnected, error, refresh } =
    useTradeStream();
  const [kiteModalOpen, setKiteModalOpen] = useState(false);
  const [paperModalOpen, setPaperModalOpen] = useState(false);
  const [chaserSettingsOpen, setChaserSettingsOpen] = useState(false);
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
    await fetch('/api/v1/session/mode', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ mode }),
    });
    refresh();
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
  };

  const hasOpenPositions = (mtm?.positions ?? []).some((p) => p.netQty !== 0);
  const exitActive = Boolean(
    safeExitRun &&
      safeExitRun.state !== 'IDLE' &&
      safeExitRun.state !== 'COMPLETED' &&
      safeExitRun.state !== 'HALTED_STUCK_SHORT',
  );

  return (
    <>
      <TopBar
        mtm={mtm}
        wsConnected={wsConnected}
        theme={theme}
        sequenceMode={sequenceMode}
        hasOpenPositions={hasOpenPositions}
        exitActive={exitActive}
        oneClickExit={oneClickExit}
        onChangeSequenceMode={setSequenceMode}
        onToggleOneClickExit={setOneClickExit}
        onTriggerSafeExit={handleExitAll}
        onOpenChaserSettings={() => setChaserSettingsOpen(true)}
        onToggleTheme={() => setTheme((prev) => (prev === 'light' ? 'dark' : 'light'))}
        onOpenPaperSim={() => setPaperModalOpen(true)}
        onOpenKiteAuth={() => setKiteModalOpen(true)}
        onSwitchMode={handleSwitchMode}
      />

      <IndexTickerStrip indices={indices} />

      <div className="kite-container">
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

        {mtm && <FeedStaleBanner feedHealth={mtm.feedHealth} />}

        <SafeExitProgressBanner run={safeExitRun} onAggressiveFill={handleAggressiveFill} />

        <RiskControlBar riskStatus={riskStatus} onUpdated={refresh} />

        <EntryBucketPanel buckets={buckets} onUpdated={refresh} />

        <KpiStrip mtm={mtm} riskStatus={riskStatus} />

        <main className="kite-workspace">
          <PositionsTable
            positions={mtm?.positions ?? []}
            closedPositions={mtm?.closedPositions ?? []}
            totalRealMtm={mtm?.totalRealMtm ?? 0}
            totalRealizedPnl={mtm?.totalRealizedPnl ?? 0}
            isPaperMode={(mtm?.mode ?? 'PAPER') === 'PAPER'}
            riskStatus={riskStatus}
            onToggleExclude={handleToggleExclude}
            onAutoLockHedge={handleAutoLockHedge}
            onClearPaperHistory={handleClearPaperHistory}
          />
          <LiveStatusLog events={auditEvents} onClearAll={handleClearAuditLogs} />
        </main>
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
