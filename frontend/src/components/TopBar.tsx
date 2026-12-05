import { useEffect, useState } from 'react';
import type { ActivePage, ExitSequenceMode, MtmSnapshot } from '../types';

interface TopBarProps {
  mtm: MtmSnapshot | null;
  wsConnected: boolean;
  theme: 'light' | 'dark';
  activePage: ActivePage;
  openOrdersCount: number;
  sequenceMode: ExitSequenceMode;
  hasOpenPositions: boolean;
  exitActive: boolean;
  oneClickExit: boolean;
  onSelectPage: (page: ActivePage) => void;
  onChangeSequenceMode: (mode: ExitSequenceMode) => void;
  onToggleOneClickExit: (enabled: boolean) => void;
  onTriggerSafeExit: () => void;
  onOpenChaserSettings: () => void;
  onToggleTheme: () => void;
  onOpenPaperSim: () => void;
  onOpenKiteAuth: () => void;
  onSwitchMode: (mode: 'PAPER' | 'LIVE') => void;
}

export function TopBar({
  mtm,
  wsConnected,
  theme,
  activePage,
  openOrdersCount,
  sequenceMode,
  hasOpenPositions,
  exitActive,
  oneClickExit,
  onSelectPage,
  onChangeSequenceMode,
  onToggleOneClickExit,
  onTriggerSafeExit,
  onOpenChaserSettings,
  onToggleTheme,
  onOpenPaperSim,
  onOpenKiteAuth,
  onSwitchMode,
}: TopBarProps) {
  const [confirmingExit, setConfirmingExit] = useState(false);

  useEffect(() => {
    if (!hasOpenPositions || exitActive) {
      setConfirmingExit(false);
    }
  }, [hasOpenPositions, exitActive]);

  const mode = mtm?.mode ?? 'PAPER';
  const feedHealthy = mtm?.feedHealth.healthy ?? true;
  const kiteConnected = mtm?.kiteConnected ?? false;

  const handleExitClick = () => {
    if (oneClickExit) {
      onTriggerSafeExit();
      return;
    }
    setConfirmingExit(true);
  };

  const handleConfirmExit = () => {
    setConfirmingExit(false);
    onTriggerSafeExit();
  };

  return (
    <header className="kite-nav">
      <div className="kite-nav-inner">
        <div className="kite-brand">
          <svg width="22" height="22" viewBox="0 0 24 24" fill="none" aria-hidden="true">
            <path d="M2 12L12 2L22 12L12 15L2 12Z" fill="#ff5722" />
            <path d="M12 15L22 12L12 22L8 18L12 15Z" fill="#e64a19" />
          </svg>
          <h1 className="kite-brand-name">TradeGrid</h1>
          <span className={`mode-chip ${mode === 'PAPER' ? 'paper' : 'live'}`}>{mode}</span>
        </div>

        <nav className="kite-nav-right" aria-label="Primary">
          <div className="kite-nav-tabs" role="tablist" aria-label="Workspace pages">
            <button
              type="button"
              role="tab"
              aria-selected={activePage === 'POSITIONS'}
              className={`kite-nav-tab ${activePage === 'POSITIONS' ? 'active' : ''}`}
              onClick={() => onSelectPage('POSITIONS')}
            >
              Positions
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={activePage === 'ORDERS'}
              className={`kite-nav-tab ${activePage === 'ORDERS' ? 'active' : ''}`}
              onClick={() => onSelectPage('ORDERS')}
            >
              Orders{openOrdersCount > 0 ? ` (${openOrdersCount})` : ''}
            </button>
          </div>

          <span className="kite-status-text">
            <span className={`status-dot ${feedHealthy && wsConnected ? '' : 'stale'}`} aria-hidden="true" />
            {!feedHealthy ? 'FEED STALE' : wsConnected ? 'LIVE' : 'CONNECTING'}
          </span>

          <div className="exit-controls">
            <select
              className="exit-seq-select"
              aria-label="Safe Exit Sequence Mode"
              value={sequenceMode}
              disabled={exitActive}
              onChange={(e) => onChangeSequenceMode(e.target.value as ExitSequenceMode)}
            >
              <option value="ALL_SHORTS_THEN_ALL_LONGS">All Shorts → Longs</option>
              <option value="INTERLEAVED_BATCHES">Interleaved Batches</option>
            </select>

            <label className="one-click-toggle" title="Skip confirmation prompt when clicking Exit All">
              <input
                type="checkbox"
                checked={oneClickExit}
                onChange={(e) => onToggleOneClickExit(e.target.checked)}
              />
              <span>1-Click</span>
            </label>

            {confirmingExit ? (
              <div className="exit-confirm-group">
                <button
                  type="button"
                  className="btn btn-danger"
                  onClick={handleConfirmExit}
                >
                  Confirm Exit All
                </button>
                <button
                  type="button"
                  className="btn"
                  onClick={() => setConfirmingExit(false)}
                >
                  Cancel
                </button>
              </div>
            ) : (
              <button
                type="button"
                className="btn btn-danger"
                disabled={!hasOpenPositions || exitActive}
                onClick={handleExitClick}
              >
                {exitActive ? 'Exiting...' : 'EXIT ALL (Safe Mode)'}
              </button>
            )}

            <button type="button" className="btn" onClick={onOpenChaserSettings}>
              Exit Settings
            </button>
          </div>

          {mode === 'PAPER' ? (
            kiteConnected && (
              <button type="button" className="btn" onClick={() => onSwitchMode('LIVE')}>
                Switch to Live
              </button>
            )
          ) : (
            <button type="button" className="btn" onClick={() => onSwitchMode('PAPER')}>
              Switch to Paper
            </button>
          )}

          {mode === 'PAPER' && (
            <button type="button" className="btn" onClick={onOpenPaperSim}>
              Paper Sim
            </button>
          )}

          {kiteConnected ? (
            <button type="button" className="btn btn-green" onClick={onOpenKiteAuth}>
              Broker Connected
            </button>
          ) : (
            <button type="button" className="btn btn-orange" onClick={onOpenKiteAuth}>
              Broker Auth
            </button>
          )}

          <button
            type="button"
            className="btn"
            onClick={onToggleTheme}
            title={`Switch to ${theme === 'light' ? 'dark' : 'light'} mode`}
          >
            {theme === 'light' ? 'Dark' : 'Light'}
          </button>
        </nav>
      </div>
    </header>
  );
}
