import { memo } from 'react';
import { formatIstTime, formatSignedInr } from '../format';
import type { MtmSnapshot, RiskStatusSnapshot } from '../types';

interface KpiStripProps {
  mtm: MtmSnapshot | null;
  riskStatus: RiskStatusSnapshot | null;
}

export const KpiStrip = memo(function KpiStrip({ mtm, riskStatus }: KpiStripProps) {
  const realMtm = mtm?.totalRealMtm ?? 0;
  const realized = mtm?.totalRealizedPnl ?? 0;
  const separated = Boolean(riskStatus && !riskStatus.policy.includeExcludedInMtm);
  const displayMtm = separated && riskStatus ? riskStatus.eligibleRealMtm : realMtm;
  const rawNetPnl = realMtm + realized;
  const totalNetPnl = Math.abs(rawNetPnl) < 0.005 ? 0 : Math.round(rawNetPnl * 100) / 100;

  const mtmClass = displayMtm > 0 ? 'pos' : displayMtm < 0 ? 'neg' : '';
  const realizedClass = realized > 0 ? 'pos' : realized < 0 ? 'neg' : '';
  const netPnlClass = totalNetPnl > 0 ? 'pos' : totalNetPnl < 0 ? 'neg' : '';

  return (
    <section className="kite-summary-strip" aria-label="MTM Summary">
      <div className="summary-metrics">
        <div className="summary-item">
          <span className="summary-label">
            {separated ? 'Eligible Realizable MTM' : 'Realizable MTM (Open)'}
          </span>
          <span className={`summary-value-lg num ${mtmClass}`}>{formatSignedInr(displayMtm)}</span>
          <span className="summary-sub">
            {separated && riskStatus
              ? `Excluded MTM: ${formatSignedInr(riskStatus.excludedRealMtm)}`
              : '5-level depth sweep'}
          </span>
        </div>

        <div className="summary-item">
          <span className="summary-label">Realized Today</span>
          <span className={`summary-value-md num ${realizedClass}`}>{formatSignedInr(realized)}</span>
          <span className="summary-sub">Closed trades</span>
        </div>

        <div className="summary-item summary-item-divider">
          <span className="summary-label">Total P&amp;L (Live)</span>
          <span className={`summary-value-lg num ${netPnlClass}`}>{formatSignedInr(totalNetPnl)}</span>
          <span className="summary-sub">
            {separated ? 'All open MTM + Realized' : 'Open MTM + Realized'}
          </span>
        </div>
      </div>

      <div className="summary-item" style={{ textAlign: 'right' }}>
        <span className="summary-label">Last Evaluated</span>
        <span className="summary-sub num">
          {mtm?.evaluatedAt ? `${formatIstTime(mtm.evaluatedAt)} IST` : '—'}
        </span>
      </div>
    </section>
  );
});
