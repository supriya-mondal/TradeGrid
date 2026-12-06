import { useState } from 'react';
import { formatPrice, formatSignedInr } from '../format';
import type { SafeExitRunSnapshot, SafeExitState } from '../types';

interface SafeExitProgressBannerProps {
  run: SafeExitRunSnapshot | null;
  onAggressiveFill: (chaserId: string) => void;
  onAbort: () => void;
  onDismiss: (runId: string) => void;
}

const STEP_ORDER: SafeExitState[] = [
  'CANCELLING_OPEN_ORDERS',
  'RECONCILING_POSITIONS',
  'CLOSING_SHORTS',
  'CLOSING_LONGS',
  'COMPLETED',
];

const DISMISSED_RUN_STORAGE_KEY = 'tradegrid-dismissed-safe-exit-run-id';

export function SafeExitProgressBanner({
  run,
  onAggressiveFill,
  onAbort,
  onDismiss,
}: SafeExitProgressBannerProps) {
  const [dismissedRunId, setDismissedRunId] = useState<string | null>(() => {
    try {
      return localStorage.getItem(DISMISSED_RUN_STORAGE_KEY);
    } catch {
      return null;
    }
  });

  if (!run || dismissedRunId === run.runId) {
    return null;
  }

  const isHalted = run.state === 'HALTED_STUCK_SHORT';
  const isCompleted = run.state === 'COMPLETED';
  const isCancelled = run.state === 'CANCELLED';
  const isRunning = !isHalted && !isCompleted && !isCancelled;
  const canDismiss = isHalted || isCompleted || isCancelled;

  const currentIdx =
    isHalted || isCancelled
      ? STEP_ORDER.indexOf('CLOSING_SHORTS')
      : STEP_ORDER.indexOf(run.state);

  const steps = [
    { key: 'CANCELLING_OPEN_ORDERS', label: '1. Cancel Working Orders' },
    { key: 'RECONCILING_POSITIONS', label: '2. Reconcile Positions' },
    {
      key: 'CLOSING_SHORTS',
      label: `3. Close Shorts (${run.shortsCompleted}/${run.shortsTotal})`,
    },
    {
      key: 'CLOSING_LONGS',
      label: `4. Close Longs (${run.longsCompleted}/${run.longsTotal})`,
    },
    {
      key: 'COMPLETED',
      label: isHalted ? 'Halted (Zero-Naked-Short)' : isCancelled ? 'Cancelled' : '5. Completed',
    },
  ];

  return (
    <section
      className={`exit-progress-banner ${isHalted ? 'halted' : isCompleted ? 'completed' : 'active'}`}
      aria-live="polite"
    >
      <div className="exit-banner-head">
        <div>
          <strong>Safe Exit {run.runId}</strong>
          <span className="exch-tag">
            {run.exitMode} · {run.sequenceMode === 'INTERLEAVED_BATCHES' ? `Interleaved (${run.batchLots}L)` : 'Shorts → Longs'}
          </span>
          <span className="exch-tag num">
            Decision MTM: {formatSignedInr(run.decisionRealMtm)}
          </span>
        </div>

        <div className="exit-banner-actions">
          <span className={`status-tag ${isHalted || isCancelled ? 'danger' : isCompleted ? 'ok' : 'warn'}`}>
            {run.state}
          </span>
          {isRunning && (
            <button
              type="button"
              className="btn btn-danger"
              onClick={onAbort}
            >
              Cancel Exit
            </button>
          )}
          {canDismiss && (
            <button
              type="button"
              className="btn"
              onClick={() => {
                setDismissedRunId(run.runId);
                try {
                  localStorage.setItem(DISMISSED_RUN_STORAGE_KEY, run.runId);
                } catch {
                  // ignore storage errors
                }
                onDismiss(run.runId);
              }}
            >
              Dismiss
            </button>
          )}
        </div>
      </div>

      <div className="exit-steps">
        {steps.map((step, idx) => {
          let stepClass = 'pending';
          if ((isHalted || isCancelled) && idx === 4) {
            stepClass = 'failed';
          } else if (isCompleted || idx < currentIdx) {
            stepClass = 'done';
          } else if (idx === currentIdx) {
            stepClass = isHalted || isCancelled ? 'failed' : 'active';
          }
          return (
            <div key={step.key} className={`exit-step ${stepClass}`}>
              {step.label}
            </div>
          );
        })}
      </div>

      <div className="exit-summary">{run.summary}</div>

      {run.activeChasers.length > 0 && (
        <div className="chaser-list">
          {run.activeChasers.map((chaser) => {
            const isTerminal =
              chaser.status === 'FILLED' ||
              chaser.status === 'FAILED_STUCK' ||
              chaser.status === 'CANCELLED';
            const canAggressive =
              !isTerminal && (chaser.profile === 'LONG_EXIT' || chaser.profile === 'SHORT_EXIT');
            const isBuyProfile = chaser.profile === 'SHORT_EXIT' || chaser.profile === 'ENTRY_BUY';
            const profileLabel =
              chaser.profile === 'SHORT_EXIT'
                ? 'SHORT BUY'
                : chaser.profile === 'LONG_EXIT'
                  ? 'LONG SELL'
                  : chaser.profile;

            return (
              <div key={chaser.chaserId} className="chaser-row">
                <div className="chaser-main">
                  <span className="chaser-symbol">{chaser.tradingSymbol}</span>
                  <span className={`product-tag ${isBuyProfile ? 'MIS' : 'NRML'}`}>
                    {profileLabel}
                  </span>
                  <span className="num">
                    {chaser.filledQty}/{chaser.targetQty} qty
                  </span>
                  <span className="num">
                    Limit: {chaser.currentLimitPrice != null ? formatPrice(chaser.currentLimitPrice) : '—'}
                  </span>
                  <span className="num exch-tag">
                    Mods: {chaser.modificationCount}/{chaser.maxModsBeforeReplace}
                  </span>
                </div>

                <div className="chaser-right">
                  <span
                    className={`status-tag ${
                      chaser.status === 'FAILED_STUCK'
                        ? 'danger'
                        : chaser.status === 'FILLED'
                          ? 'ok'
                          : 'warn'
                    }`}
                  >
                    {chaser.status}
                  </span>
                  {canAggressive && (
                    <button
                      type="button"
                      className="btn btn-orange"
                      onClick={() => onAggressiveFill(chaser.chaserId)}
                    >
                      Aggressive Fill
                    </button>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      )}
    </section>
  );
}
