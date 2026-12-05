import { useEffect, useRef, useState, type FormEvent } from 'react';
import type { ChaserConfig, ExitSequenceMode } from '../types';

interface ChaserSettingsDrawerProps {
  open: boolean;
  onClose: () => void;
  onSaved: (config: ChaserConfig) => void;
}

export function ChaserSettingsDrawer({ open, onClose, onSaved }: ChaserSettingsDrawerProps) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const [config, setConfig] = useState<ChaserConfig | null>(null);
  const [capPctText, setCapPctText] = useState('2');
  const [saving, setSaving] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open && !dialog.open) {
      setErrorMsg(null);
      dialog.showModal();
      fetch('/api/v1/settings/chaser')
        .then((res) => {
          if (!res.ok) throw new Error(`HTTP ${res.status}`);
          return res.json();
        })
        .then((loaded: ChaserConfig) => {
          setConfig(loaded);
          setCapPctText(String(Number((loaded.shortSafetyCapPct * 100).toFixed(2))));
        })
        .catch((err) => {
          setErrorMsg(err instanceof Error ? err.message : 'Failed to load exit settings');
        });
    } else if (!open && dialog.open) {
      dialog.close();
    }
  }, [open]);

  const handleSave = async (e: FormEvent) => {
    e.preventDefault();
    if (!config) return;
    setSaving(true);
    setErrorMsg(null);
    try {
      const payload: ChaserConfig = {
        ...config,
        shortSafetyCapPct: Number(capPctText) / 100,
      };
      const res = await fetch('/api/v1/settings/chaser', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      const saved: ChaserConfig = await res.json();
      onSaved(saved);
      onClose();
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : 'Failed to save settings');
    } finally {
      setSaving(false);
    }
  };

  return (
    <dialog ref={dialogRef} className="settings-drawer" aria-labelledby="chaser-settings-title" onClose={onClose}>
      <div className="kite-dialog-header orange">
        <h1 id="chaser-settings-title">Safe Exit Settings (MVP)</h1>
        <button type="button" className="kite-dialog-close" onClick={onClose} aria-label="Close">
          ×
        </button>
      </div>

      <div className="kite-dialog-body">
        {errorMsg && (
          <div className="kite-banner danger" role="alert">
            {errorMsg}
          </div>
        )}

        {!config ? (
          <div className="summary-sub">Loading settings...</div>
        ) : (
          <form id="chaser-settings-form" onSubmit={handleSave} className="form-grid">
            <label className="field">
              Default Exit Sequence
              <select
                value={config.defaultSequenceMode}
                onChange={(e) =>
                  setConfig({ ...config, defaultSequenceMode: e.target.value as ExitSequenceMode })
                }
              >
                <option value="ALL_SHORTS_THEN_ALL_LONGS">All Shorts → All Longs</option>
                <option value="INTERLEAVED_BATCHES">Interleaved Batches</option>
              </select>
            </label>

            <label className="field">
              Interleaved Batch Size (Lots)
              <input
                type="number"
                min={1}
                value={config.defaultBatchLots}
                onChange={(e) => setConfig({ ...config, defaultBatchLots: Number(e.target.value) })}
              />
            </label>

            <label className="field">
              Short Safety Cap (%)
              <input
                type="number"
                min="0.1"
                step="0.1"
                value={capPctText}
                onChange={(e) => setCapPctText(e.target.value)}
              />
            </label>

            <label className="field">
              Long Step Interval (ms)
              <input
                type="number"
                min={100}
                step={100}
                value={config.longStepIntervalMs}
                onChange={(e) => setConfig({ ...config, longStepIntervalMs: Number(e.target.value) })}
              />
            </label>
          </form>
        )}
      </div>

      <div className="kite-dialog-footer">
        <button type="button" className="btn" onClick={onClose}>
          Cancel
        </button>
        <button
          type="submit"
          form="chaser-settings-form"
          className="btn btn-orange"
          disabled={saving || !config}
        >
          {saving ? 'Saving...' : 'Save Settings'}
        </button>
      </div>
    </dialog>
  );
}
