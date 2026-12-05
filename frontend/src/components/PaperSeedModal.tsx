import { useEffect, useRef, useState, type FormEvent } from 'react';
import type {
  Instrument,
  InstrumentChainResponse,
  PaperScenario,
  UnderlyingInfo,
} from '../types';

interface PaperSeedModalProps {
  open: boolean;
  onClose: () => void;
  onUpdated: () => void;
}

export function PaperSeedModal({ open, onClose, onUpdated }: PaperSeedModalProps) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const [underlyings, setUnderlyings] = useState<UnderlyingInfo[]>([]);
  const [underlying, setUnderlying] = useState('NIFTY');
  const [instruments, setInstruments] = useState<Instrument[]>([]);
  const [symbol, setSymbol] = useState('NIFTY26000CE');
  const [product, setProduct] = useState<'NRML' | 'MIS'>('NRML');
  const [lots, setLots] = useState(30);
  const [isShort, setIsShort] = useState(true);
  const [avgPrice, setAvgPrice] = useState('125.00');
  const [activeScenario, setActiveScenario] = useState<PaperScenario>('NORMAL');
  const [forceRejectSymbols, setForceRejectSymbols] = useState<string[]>([]);
  const [tickIntervalMs, setTickIntervalMs] = useState<number>(500);
  const [maxTickStep, setMaxTickStep] = useState<number>(2);
  const [submitting, setSubmitting] = useState(false);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open && !dialog.open) {
      dialog.showModal();
      fetch('/api/v1/instruments/underlyings')
        .then((r) => (r.ok ? r.json() : []))
        .then((list: UnderlyingInfo[]) => {
          setUnderlyings(list);
          if (list.length > 0 && !list.some((u) => u.underlying === underlying)) {
            setUnderlying(list[0].underlying);
          }
        })
        .catch(() => {});
      fetch('/api/v1/paper/state')
        .then((r) => (r.ok ? r.json() : null))
        .then(
          (
            st: {
              scenario?: PaperScenario;
              forceRejectSymbols?: string[];
              tickIntervalMs?: number;
              maxTickStep?: number;
            } | null,
          ) => {
            if (st?.scenario) setActiveScenario(st.scenario);
            if (Array.isArray(st?.forceRejectSymbols)) setForceRejectSymbols(st.forceRejectSymbols);
            if (typeof st?.tickIntervalMs === 'number') setTickIntervalMs(st.tickIntervalMs);
            if (typeof st?.maxTickStep === 'number') setMaxTickStep(st.maxTickStep);
          },
        )
        .catch(() => {});
    } else if (!open && dialog.open) {
      dialog.close();
    }
  }, [open]);

  useEffect(() => {
    if (!open || !underlying) return;
    fetch(`/api/v1/instruments/chain?underlying=${encodeURIComponent(underlying)}&strikesAroundAtm=20`)
      .then((r) => (r.ok ? r.json() : null))
      .then((data: InstrumentChainResponse | null) => {
        if (!data) return;
        setInstruments(data.instruments);
        if (
          data.instruments.length > 0 &&
          !data.instruments.some((i) => i.tradingSymbol === symbol)
        ) {
          const atmCe =
            data.instruments.find((i) => i.strike === data.atmStrike && i.optionType === 'CE') ??
            data.instruments[0];
          setSymbol(atmCe.tradingSymbol);
        }
      })
      .catch(() => {});
  }, [open, underlying]);

  const seedPreset27Lot = async () => {
    setSubmitting(true);
    try {
      await fetch('/api/v1/paper/positions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          resetExisting: true,
          positions: [
            {
              tradingSymbol: 'NIFTY26000CE',
              product: 'NRML',
              lots: 30,
              isShort: true,
              averagePrice: 128.5,
              realizedPnl: 0,
            },
            {
              tradingSymbol: 'NIFTY27000CE',
              product: 'NRML',
              lots: 30,
              isShort: false,
              averagePrice: 42.0,
              realizedPnl: 1250,
            },
          ],
        }),
      });
      onUpdated();
      onClose();
    } finally {
      setSubmitting(false);
    }
  };

  const seedRestingBrokerOrder = async () => {
    setSubmitting(true);
    try {
      await fetch('/api/v1/paper/orders', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          tradingSymbol: 'NIFTY26000CE',
          product: 'NRML',
          side: 'SELL',
          lots: 5,
          limitPrice: 250.0,
        }),
      });
      onUpdated();
      onClose();
    } finally {
      setSubmitting(false);
    }
  };

  const handleCustomSubmit = async (e: FormEvent) => {
    e.preventDefault();
    setSubmitting(true);
    try {
      await fetch('/api/v1/paper/positions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          resetExisting: false,
          positions: [
            {
              tradingSymbol: symbol,
              product,
              lots: Number(lots),
              isShort,
              averagePrice: Number(avgPrice),
              realizedPnl: 0,
            },
          ],
        }),
      });
      onUpdated();
      onClose();
    } finally {
      setSubmitting(false);
    }
  };

  const triggerScenario = async (scenario: PaperScenario) => {
    setActiveScenario(scenario);
    await fetch('/api/v1/paper/scenario', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ scenario }),
    });
    onUpdated();
  };

  const isSymbolRejected = forceRejectSymbols.includes(symbol);

  const toggleSimulateReject = async () => {
    const nextReject = !isSymbolRejected;
    await fetch('/api/v1/paper/simulate-reject', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ tradingSymbol: symbol, reject: nextReject }),
    });
    setForceRejectSymbols((prev) =>
      nextReject ? Array.from(new Set([...prev, symbol])) : prev.filter((s) => s !== symbol),
    );
    onUpdated();
  };

  const updateSimSettings = async (nextInterval: number, nextStep: number) => {
    setTickIntervalMs(nextInterval);
    setMaxTickStep(nextStep);
    await fetch('/api/v1/paper/sim-settings', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ tickIntervalMs: nextInterval, maxTickStep: nextStep }),
    });
    onUpdated();
  };

  const clearAll = async () => {
    await fetch('/api/v1/paper/positions', { method: 'DELETE' });
    onUpdated();
    onClose();
  };

  return (
    <dialog ref={dialogRef} aria-labelledby="paper-modal-title" onClose={onClose}>
      <div className="kite-dialog-header blue">
        <h1 id="paper-modal-title">Paper Simulator</h1>
        <button type="button" className="kite-dialog-close" onClick={onClose} aria-label="Close">
          ×
        </button>
      </div>

      <div className="kite-dialog-body">
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
          <button
            type="button"
            className="btn btn-blue"
            disabled={submitting}
            onClick={seedPreset27Lot}
            autoFocus
          >
            Load 30L NIFTY 26000 CE Short + 30L 27000 CE Long
          </button>
          <button
            type="button"
            className="btn"
            disabled={submitting}
            onClick={seedRestingBrokerOrder}
          >
            Seed Resting Broker Order (SELL 5L 26000CE @ ₹250)
          </button>
        </div>

        <form id="paper-seed-form" onSubmit={handleCustomSubmit} className="form-grid">
          <label className="field">
            Underlying
            <select value={underlying} onChange={(e) => setUnderlying(e.target.value)}>
              {underlyings.length === 0 ? (
                <>
                  <option value="NIFTY">NIFTY</option>
                  <option value="BANKNIFTY">BANKNIFTY</option>
                  <option value="SENSEX">SENSEX</option>
                </>
              ) : (
                underlyings.map((u) => (
                  <option key={u.underlying} value={u.underlying}>
                    {u.underlying} (ATM {u.atmStrike})
                  </option>
                ))
              )}
            </select>
          </label>

          <label className="field">
            Instrument (±20 ATM)
            <select value={symbol} onChange={(e) => setSymbol(e.target.value)}>
              {instruments.length === 0 ? (
                <option value="NIFTY26000CE">NIFTY26000CE</option>
              ) : (
                instruments.map((inst) => (
                  <option key={inst.tradingSymbol} value={inst.tradingSymbol}>
                    {inst.strike} {inst.optionType} — {inst.tradingSymbol}
                  </option>
                ))
              )}
            </select>
          </label>

          <label className="field">
            Product
            <select value={product} onChange={(e) => setProduct(e.target.value as 'NRML' | 'MIS')}>
              <option value="NRML">NRML</option>
              <option value="MIS">MIS</option>
            </select>
          </label>

          <label className="field">
            Side
            <select value={isShort ? 'SHORT' : 'LONG'} onChange={(e) => setIsShort(e.target.value === 'SHORT')}>
              <option value="SHORT">SHORT (Sell)</option>
              <option value="LONG">LONG (Buy)</option>
            </select>
          </label>

          <label className="field">
            Lots
            <input
              type="number"
              min={1}
              value={lots}
              onChange={(e) => setLots(Number(e.target.value))}
            />
          </label>

          <label className="field">
            Avg. Price (₹)
            <input
              type="number"
              step="0.05"
              min="0.05"
              value={avgPrice}
              onChange={(e) => setAvgPrice(e.target.value)}
            />
          </label>
        </form>

        <div>
          <div className="summary-label" style={{ marginBottom: 6 }}>
            Feed Scenario
          </div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
            {(['NORMAL', 'THIN_BOOK', 'STALE_FEED', 'ZERO_ASK', 'ZERO_BID'] as PaperScenario[]).map((sc) => (
              <button
                key={sc}
                type="button"
                className={`btn ${activeScenario === sc ? 'btn-blue' : ''}`}
                onClick={() => triggerScenario(sc)}
              >
                {sc}
              </button>
            ))}
          </div>
        </div>

        <div>
          <div className="summary-label" style={{ marginBottom: 6 }}>
            Simulator Speed &amp; Price Movement
          </div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6, marginBottom: 6 }}>
            {[
              { label: 'Fast (500ms)', ms: 500 },
              { label: 'Normal (1000ms)', ms: 1000 },
              { label: 'Slow (2000ms)', ms: 2000 },
            ].map((opt) => (
              <button
                key={opt.ms}
                type="button"
                className={`btn ${tickIntervalMs === opt.ms ? 'btn-blue' : ''}`}
                onClick={() => updateSimSettings(opt.ms, maxTickStep)}
              >
                {opt.label}
              </button>
            ))}
          </div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
            {[
              { label: 'Calm (±1 tick)', step: 1 },
              { label: 'Normal (±2 ticks)', step: 2 },
              { label: 'Volatile (±5 ticks)', step: 5 },
            ].map((opt) => (
              <button
                key={opt.step}
                type="button"
                className={`btn ${maxTickStep === opt.step ? 'btn-blue' : ''}`}
                onClick={() => updateSimSettings(tickIntervalMs, opt.step)}
              >
                {opt.label}
              </button>
            ))}
          </div>
        </div>

        <div>
          <div className="summary-label" style={{ marginBottom: 6 }}>
            Fault Injection ({symbol})
          </div>
          <button
            type="button"
            className={`btn ${isSymbolRejected ? 'btn-danger' : ''}`}
            onClick={toggleSimulateReject}
          >
            {isSymbolRejected ? `Simulate Reject: ON (${symbol})` : `Simulate Reject: OFF (${symbol})`}
          </button>
        </div>
      </div>

      <div className="kite-dialog-footer">
        <button type="button" className="btn" onClick={clearAll}>
          Clear All
        </button>
        <button type="button" className="btn" onClick={onClose}>
          Cancel
        </button>
        <button type="submit" form="paper-seed-form" className="btn btn-blue" disabled={submitting}>
          Save
        </button>
      </div>
    </dialog>
  );
}
