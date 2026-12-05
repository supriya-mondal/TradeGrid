import { useState } from 'react';
import { formatIstTime } from '../format';
import type { AuditEvent } from '../types';

interface LiveStatusLogProps {
  events: AuditEvent[];
  onClearAll: () => Promise<void>;
}

export function LiveStatusLog({ events, onClearAll }: LiveStatusLogProps) {
  const [warnOnly, setWarnOnly] = useState(false);
  const [clearing, setClearing] = useState(false);

  const visible = warnOnly ? events.filter((e) => e.severity !== 'INFO') : events;

  const handleClear = async () => {
    setClearing(true);
    try {
      await onClearAll();
    } finally {
      setClearing(false);
    }
  };

  return (
    <aside className="log-panel" aria-labelledby="live-log-heading">
      <div className="section-header">
        <div>
          <h2 id="live-log-heading" className="section-title">
            Activity Log
          </h2>
          <span className="summary-sub">7d retention</span>
        </div>

        <div className="tab-group" role="group" aria-label="Log actions">
          <button
            type="button"
            className={`tab-btn ${!warnOnly ? 'active' : ''}`}
            onClick={() => setWarnOnly(false)}
          >
            All
          </button>
          <button
            type="button"
            className={`tab-btn ${warnOnly ? 'active' : ''}`}
            onClick={() => setWarnOnly(true)}
          >
            Warn+
          </button>
          <button
            type="button"
            className="btn-link"
            style={{ fontSize: 11, padding: '2px 4px', cursor: 'pointer' }}
            disabled={clearing || events.length === 0}
            onClick={handleClear}
          >
            Clear All
          </button>
        </div>
      </div>

      <div className="log-list">
        {visible.length === 0 ? (
          <div className="empty-box">
            {warnOnly ? 'No warnings or errors.' : 'No activity recorded yet.'}
          </div>
        ) : (
          visible.map((ev) => (
            <div key={`${ev.id}-${ev.timestamp}`} className="log-row">
              <div className="log-row-meta">
                <span className={`log-sev-${ev.severity}`}>
                  {ev.severity} • {ev.category}
                </span>
                <span className="num">{formatIstTime(ev.timestamp)}</span>
              </div>
              <div>{ev.message}</div>
            </div>
          ))
        )}
      </div>
    </aside>
  );
}
