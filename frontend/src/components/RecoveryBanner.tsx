interface RecoveryBannerProps {
  onResume: () => void;
}

export function RecoveryBanner({ onResume }: RecoveryBannerProps) {
  return (
    <div className="kite-banner warn" role="status">
      <div>
        <strong>RECOVERY_PAUSED:</strong> Backend restarted with prior active state. Live Real MTM monitoring is
        active, while automated execution remains paused until you confirm.
      </div>
      <button type="button" className="btn" onClick={onResume}>
        Resume Automation
      </button>
    </div>
  );
}
