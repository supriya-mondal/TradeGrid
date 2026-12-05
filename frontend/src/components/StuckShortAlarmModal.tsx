import { useEffect, useRef, useState } from 'react';
import type { SafeExitRunSnapshot } from '../types';

interface StuckShortAlarmModalProps {
  run: SafeExitRunSnapshot | null;
  onAggressiveFill: () => Promise<void>;
}

export function StuckShortAlarmModal({ run, onAggressiveFill }: StuckShortAlarmModalProps) {
  const dialogRef = useRef<HTMLDialogElement>(null);
  const [acknowledgedRunId, setAcknowledgedRunId] = useState<string | null>(null);
  const [muted, setMuted] = useState(false);

  const shouldShow = Boolean(
    run && run.state === 'HALTED_STUCK_SHORT' && acknowledgedRunId !== run.runId,
  );

  useEffect(() => {
    if (run && run.state === 'HALTED_STUCK_SHORT' && acknowledgedRunId !== run.runId) {
      setMuted(false);
    }
  }, [run?.runId, run?.state, acknowledgedRunId]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (shouldShow && !dialog.open) {
      dialog.showModal();
    } else if (!shouldShow && dialog.open) {
      dialog.close();
    }
  }, [shouldShow]);

  useEffect(() => {
    if (!shouldShow || muted) return;

    let audioCtx: AudioContext | null = null;
    const playTone = () => {
      try {
        const AudioCtor =
          window.AudioContext ||
          (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
        if (!AudioCtor) return;
        if (!audioCtx) {
          audioCtx = new AudioCtor();
        }
        if (audioCtx.state === 'suspended') {
          void audioCtx.resume();
        }
        const now = audioCtx.currentTime;
        const osc = audioCtx.createOscillator();
        const gain = audioCtx.createGain();
        osc.type = 'sawtooth';
        osc.frequency.setValueAtTime(880, now);
        osc.frequency.setValueAtTime(660, now + 0.16);
        gain.gain.setValueAtTime(0.12, now);
        gain.gain.exponentialRampToValueAtTime(0.001, now + 0.35);
        osc.connect(gain);
        gain.connect(audioCtx.destination);
        osc.start(now);
        osc.stop(now + 0.36);
      } catch {
        // Ignore audio errors if browser autoplay policy restricts playback
      }
    };

    playTone();
    const timer = window.setInterval(playTone, 1100);
    return () => {
      window.clearInterval(timer);
      if (audioCtx) {
        void audioCtx.close().catch(() => {});
      }
    };
  }, [shouldShow, muted]);

  const handleAcknowledge = () => {
    if (run) {
      setAcknowledgedRunId(run.runId);
    }
  };

  const handleAggressiveFill = async () => {
    handleAcknowledge();
    await onAggressiveFill();
  };

  return (
    <dialog
      ref={dialogRef}
      className="alarm-dialog"
      aria-labelledby="stuck-short-alarm-title"
      onCancel={(e) => {
        e.preventDefault();
        handleAcknowledge();
      }}
    >
      <div className="kite-dialog-header danger">
        <h1 id="stuck-short-alarm-title">CRITICAL ALARM: STUCK SHORT LEG</h1>
        <button type="button" className="kite-dialog-close" onClick={handleAcknowledge} aria-label="Close">
          ×
        </button>
      </div>

      <div className="kite-dialog-body">
        <p className="alarm-lead">
          Safe Exit halted to enforce the <strong>Zero-Naked-Short</strong> safety invariant.
          All remaining Long hedge exits have been blocked so your margin hedge stays intact.
        </p>

        {run && run.stuckShorts.length > 0 && (
          <div className="alarm-stuck-box">
            <div className="summary-label">Stuck / Rejected Short Leg(s)</div>
            <ul className="alarm-symbol-list">
              {run.stuckShorts.map((sym) => (
                <li key={sym}>
                  <strong>{sym}</strong>
                </li>
              ))}
            </ul>
          </div>
        )}

        <div className="summary-sub">
          Intervene manually on the broker terminal or clear the simulated rejection, then re-run Safe Exit.
        </div>
      </div>

      <div className="kite-dialog-footer">
        <button type="button" className="btn" onClick={() => setMuted((m) => !m)}>
          {muted ? 'Unmute Alarm' : 'Mute Alarm'}
        </button>
        <button type="button" className="btn btn-orange" onClick={handleAggressiveFill}>
          Aggressive Fill (Safety Cap)
        </button>
        <button type="button" className="btn btn-danger" onClick={handleAcknowledge} autoFocus>
          Acknowledge &amp; Inspect
        </button>
      </div>
    </dialog>
  );
}
