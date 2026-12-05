import { useEffect, useState } from 'react';
import { formatSignedInr } from '../format';
import type { GlobalRiskPolicy, RiskPolicyState, RiskStatusSnapshot } from '../types';

interface RiskControlBarProps {
  riskStatus: RiskStatusSnapshot | null;
  onUpdated: () => void;
}

const DEFAULT_POLICY: GlobalRiskPolicy = {
  profitTargetEnabled: false,
  profitTarget: 30000,
  lossLimitEnabled: false,
  lossLimit: -15000,
  lockAndTrailEnabled: false,
  lockActivationProfit: 30000,
  lockInitialFloor: 27500,
  trailStepGain: 2000,
  trailStepFloor: 2000,
  currentLockFloor: null,
  lockPeakProfit: null,
  debounceMs: 500,
  includeExcludedInMtm: true,
  armed: false,
  state: 'DISARMED',
  lastTriggerReason: null,
  lastTriggeredAt: null,
};

function stateLabel(state: RiskPolicyState): string {
  switch (state) {
    case 'ARMED':
      return 'ARMED';
    case 'LOCKED':
      return 'LOCKED';
    case 'TRIGGERED_DISARMED':
      return 'TRIGGERED (DISARMED)';
    case 'PAUSED_STALE_FEED':
      return 'PAUSED — STALE FEED';
    case 'RECOVERY_PAUSED':
      return 'RECOVERY PAUSED';
    default:
      return 'DISARMED';
  }
}

export function RiskControlBar({ riskStatus, onUpdated }: RiskControlBarProps) {
  const [draft, setDraft] = useState<GlobalRiskPolicy>(riskStatus?.policy ?? DEFAULT_POLICY);
  const [lockExpanded, setLockExpanded] = useState(false);
  const [saving, setSaving] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [dirty, setDirty] = useState(false);

  useEffect(() => {
    if (riskStatus?.policy && !dirty) {
      setDraft(riskStatus.policy);
    }
  }, [riskStatus?.policy, dirty]);

  const effectiveState: RiskPolicyState = riskStatus?.effectiveState ?? draft.state;
  const isLiveArmed =
    effectiveState === 'ARMED' ||
    effectiveState === 'LOCKED' ||
    effectiveState === 'PAUSED_STALE_FEED';

  const savePolicy = async (nextPolicy: GlobalRiskPolicy) => {
    setSaving(true);
    setErrorMsg(null);
    try {
      const res = await fetch('/api/v1/risk/policy', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(nextPolicy),
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      setDirty(false);
      onUpdated();
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to update risk policy');
    } finally {
      setSaving(false);
    }
  };

  const handleToggleIncludeExcluded = async (checked: boolean) => {
    const updated = {
      ...draft,
      includeExcludedInMtm: checked,
      armed: isLiveArmed,
    };
    setDraft(updated);
    await savePolicy(updated);
  };

  const handleResumeRisk = async () => {
    setSaving(true);
    setErrorMsg(null);
    try {
      const res = await fetch('/api/v1/risk/resume', { method: 'POST' });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      setDirty(false);
      onUpdated();
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to resume risk automation');
    } finally {
      setSaving(false);
    }
  };

  const updateField = <K extends keyof GlobalRiskPolicy>(key: K, value: GlobalRiskPolicy[K]) => {
    setDirty(true);
    setDraft((prev) => ({ ...prev, [key]: value }));
  };

  return (
    <section className="risk-control-bar" aria-label="Global Risk Triggers">
      <div className="risk-bar-header">
        <div className="risk-bar-title-group">
          <h2 className="section-title">Global Risk Triggers</h2>
          <span className={`risk-pill risk-${effectiveState}`}>{stateLabel(effectiveState)}</span>

          {effectiveState === 'LOCKED' && riskStatus?.policy.currentLockFloor != null && (
            <span className="risk-floor-badge num">
              Active Floor: {formatSignedInr(riskStatus.policy.currentLockFloor)}
            </span>
          )}

          {riskStatus?.activeBreachType && (
            <span className="status-tag warn num">
              {riskStatus.activeBreachType} ({riskStatus.activeBreachElapsedMs}/{draft.debounceMs}ms)
            </span>
          )}

          {effectiveState === 'TRIGGERED_DISARMED' && riskStatus?.policy.lastTriggerReason && (
            <span className="summary-sub">{riskStatus.policy.lastTriggerReason}</span>
          )}
        </div>

        <div className="risk-bar-right">
          <label
            className="one-click-toggle"
            title="When checked, excluded positions still count toward your Profit Target, Loss Limit, and Lock & Trail P&L (they are still never auto-exited). Uncheck to evaluate triggers on non-excluded trades only."
          >
            <input
              type="checkbox"
              checked={draft.includeExcludedInMtm}
              disabled={saving}
              onChange={(e) => handleToggleIncludeExcluded(e.target.checked)}
            />
            <span>Count excluded trades in P&amp;L</span>
          </label>

          {riskStatus && !riskStatus.policy.includeExcludedInMtm && (
            <span className="summary-sub num">
              Eligible: <strong>{formatSignedInr(riskStatus.eligibleRealMtm)}</strong> · Excluded:{' '}
              <strong>{formatSignedInr(riskStatus.excludedRealMtm)}</strong>
            </span>
          )}
        </div>
      </div>

      {errorMsg && (
        <div className="kite-banner danger" role="alert">
          {errorMsg}
        </div>
      )}

      <div className="risk-controls-grid">
        <div className="risk-field-box">
          <label className="risk-check-label">
            <input
              type="checkbox"
              checked={draft.profitTargetEnabled}
              onChange={(e) => updateField('profitTargetEnabled', e.target.checked)}
            />
            <span>Profit Target (₹)</span>
          </label>
          <input
            type="number"
            className="risk-input num"
            step="100"
            value={draft.profitTarget}
            onChange={(e) => updateField('profitTarget', Number(e.target.value))}
          />
        </div>

        <div className="risk-field-box">
          <label className="risk-check-label">
            <input
              type="checkbox"
              checked={draft.lossLimitEnabled}
              onChange={(e) => updateField('lossLimitEnabled', e.target.checked)}
            />
            <span>Loss Limit (₹)</span>
          </label>
          <input
            type="number"
            className="risk-input num"
            step="100"
            value={draft.lossLimit}
            onChange={(e) => updateField('lossLimit', Number(e.target.value))}
          />
        </div>

        <div className="risk-field-box">
          <label className="risk-check-label">
            <input
              type="checkbox"
              checked={draft.lockAndTrailEnabled}
              onChange={(e) => {
                updateField('lockAndTrailEnabled', e.target.checked);
                if (e.target.checked) setLockExpanded(true);
              }}
            />
            <span>Lock &amp; Trail</span>
          </label>
          <button
            type="button"
            className="btn"
            onClick={() => setLockExpanded((prev) => !prev)}
          >
            {lockExpanded ? 'Hide Trail Config' : 'Configure Trail'}
          </button>
        </div>

        <div className="risk-field-box">
          <span className="summary-label">Debounce (ms)</span>
          <input
            type="number"
            className="risk-input num"
            min={0}
            step={50}
            value={draft.debounceMs}
            onChange={(e) => updateField('debounceMs', Number(e.target.value))}
          />
        </div>

        <div className="risk-actions">
          {effectiveState === 'RECOVERY_PAUSED' ? (
            <button type="button" className="btn btn-orange" disabled={saving} onClick={handleResumeRisk}>
              Resume Risk Triggers
            </button>
          ) : isLiveArmed ? (
            <>
              {dirty && (
                <button
                  type="button"
                  className="btn btn-blue"
                  disabled={saving}
                  onClick={() => savePolicy({ ...draft, armed: true })}
                >
                  Apply &amp; Keep Armed
                </button>
              )}
              <button
                type="button"
                className="btn"
                disabled={saving}
                onClick={() => savePolicy({ ...draft, armed: false })}
              >
                Disarm
              </button>
            </>
          ) : (
            <button
              type="button"
              className="btn btn-orange"
              disabled={
                saving ||
                (!draft.profitTargetEnabled && !draft.lossLimitEnabled && !draft.lockAndTrailEnabled)
              }
              onClick={() => savePolicy({ ...draft, armed: true })}
            >
              Arm Triggers
            </button>
          )}
        </div>
      </div>

      {lockExpanded && (
        <div className="lock-trail-popover">
          <label className="field">
            Activation Profit (₹)
            <input
              type="number"
              step="100"
              value={draft.lockActivationProfit}
              onChange={(e) => updateField('lockActivationProfit', Number(e.target.value))}
            />
          </label>
          <label className="field">
            Initial Lock Floor (₹)
            <input
              type="number"
              step="100"
              value={draft.lockInitialFloor}
              onChange={(e) => updateField('lockInitialFloor', Number(e.target.value))}
            />
          </label>
          <label className="field">
            Trail Step Gain (+₹)
            <input
              type="number"
              min={0}
              step="100"
              value={draft.trailStepGain}
              onChange={(e) => updateField('trailStepGain', Number(e.target.value))}
            />
          </label>
          <label className="field">
            Trail Floor Raise (+₹)
            <input
              type="number"
              min={0}
              step="100"
              value={draft.trailStepFloor}
              onChange={(e) => updateField('trailStepFloor', Number(e.target.value))}
            />
          </label>
        </div>
      )}
    </section>
  );
}
