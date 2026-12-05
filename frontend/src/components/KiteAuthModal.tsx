import { useEffect, useRef, useState } from 'react';
import { formatIstTime } from '../format';

interface BrokerStatusResponse {
  mode: 'PAPER' | 'LIVE';
  kiteConnected: boolean;
  configured: boolean;
  userId: string;
  expiresAt: string;
  callbackPath: string;
}

interface LoginUrlResponse {
  configured: boolean;
  loginUrl: string;
  callbackPath: string;
}

interface KiteAuthModalProps {
  open: boolean;
  onClose: () => void;
  onUpdated: () => void;
}

export function KiteAuthModal({ open, onClose, onUpdated }: KiteAuthModalProps) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const [status, setStatus] = useState<BrokerStatusResponse | null>(null);
  const [loginUrl, setLoginUrl] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const loadAuthInfo = async () => {
    setLoading(true);
    setError(null);
    try {
      const [statusRes, loginRes] = await Promise.all([
        fetch('/api/v1/broker/status'),
        fetch('/api/v1/broker/auth/kite/login-url'),
      ]);
      if (!statusRes.ok) throw new Error(`Status check failed (HTTP ${statusRes.status})`);
      const statusData: BrokerStatusResponse = await statusRes.json();
      setStatus(statusData);

      if (loginRes.ok) {
        const loginData: LoginUrlResponse = await loginRes.json();
        setLoginUrl(loginData.loginUrl || '');
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to load broker status');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open && !dialog.open) {
      dialog.showModal();
      loadAuthInfo();
    } else if (!open && dialog.open) {
      dialog.close();
    }
  }, [open]);

  const handleRedirectLogin = () => {
    if (!loginUrl) return;
    window.location.href = loginUrl;
  };

  const handleSwitchMode = async (mode: 'PAPER' | 'LIVE') => {
    setLoading(true);
    setError(null);
    try {
      const res = await fetch('/api/v1/session/mode', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode }),
      });
      if (!res.ok) {
        const body = await res.json().catch(() => ({}));
        throw new Error(body.error || `HTTP ${res.status}`);
      }
      await loadAuthInfo();
      onUpdated();
      onClose();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to switch mode');
    } finally {
      setLoading(false);
    }
  };

  const handleLogout = async () => {
    setLoading(true);
    setError(null);
    try {
      await fetch('/api/v1/broker/auth/kite/logout', { method: 'POST' });
      await loadAuthInfo();
      onUpdated();
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Logout failed');
    } finally {
      setLoading(false);
    }
  };

  return (
    <dialog ref={dialogRef} aria-labelledby="kite-modal-title" onClose={onClose}>
      <div className="kite-dialog-header orange">
        <h1 id="kite-modal-title">TradeGrid Broker Session</h1>
        <button type="button" className="kite-dialog-close" onClick={onClose} aria-label="Close">
          ×
        </button>
      </div>

      <div className="kite-dialog-body">
        {loading && !status && <div className="summary-sub">Checking broker session status...</div>}

        {status && !status.configured && (
          <div className="kite-banner warn">
            <div>
              <strong>Broker API credentials not configured.</strong>
              <div style={{ marginTop: 4 }}>
                Set <code>KITE_API_KEY</code> and <code>KITE_API_SECRET</code> environment variables and
                register callback URL <code>http://localhost:8080{status.callbackPath}</code> in your broker
                developer console.
              </div>
            </div>
          </div>
        )}

        {status && status.configured && !status.kiteConnected && (
          <>
            <div style={{ fontSize: 13, color: 'var(--text-secondary)' }}>
              Sign in with your broker account. Your daily access token is encrypted (AES-256-GCM) in SQLite
              and expires automatically at midnight IST.
            </div>
            <div className="summary-sub">
              Callback URL: <code>http://localhost:8080{status.callbackPath}</code>
            </div>
          </>
        )}

        {status && status.kiteConnected && (
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 13 }}>
              <span style={{ color: 'var(--text-secondary)' }}>User ID</span>
              <strong>{status.userId}</strong>
            </div>
            <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 13 }}>
              <span style={{ color: 'var(--text-secondary)' }}>Active Mode</span>
              <strong>{status.mode}</strong>
            </div>
            <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: 13 }}>
              <span style={{ color: 'var(--text-secondary)' }}>Token Expires</span>
              <span className="num">
                {status.expiresAt ? `${formatIstTime(status.expiresAt)} IST (Midnight)` : 'End of Day'}
              </span>
            </div>
          </div>
        )}

        {error && (
          <div className="kite-banner danger" role="alert">
            {error}
          </div>
        )}
      </div>

      <div className="kite-dialog-footer">
        <button type="button" className="btn" onClick={onClose}>
          Close
        </button>

        {status?.configured && !status.kiteConnected && (
          <button
            type="button"
            className="btn btn-orange"
            disabled={!loginUrl || loading}
            onClick={handleRedirectLogin}
            autoFocus
          >
            Login to Broker
          </button>
        )}

        {status?.kiteConnected && (
          <>
            <button type="button" className="btn" disabled={loading} onClick={handleLogout}>
              Logout
            </button>
            {status.mode === 'PAPER' ? (
              <button
                type="button"
                className="btn btn-orange"
                disabled={loading}
                onClick={() => handleSwitchMode('LIVE')}
              >
                Switch to LIVE Mode
              </button>
            ) : (
              <button
                type="button"
                className="btn"
                disabled={loading}
                onClick={() => handleSwitchMode('PAPER')}
              >
                Switch to PAPER Mode
              </button>
            )}
          </>
        )}
      </div>
    </dialog>
  );
}
