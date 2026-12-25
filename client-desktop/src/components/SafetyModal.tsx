import React, { useCallback, useEffect, useState } from 'react';
import { avatarHue, avatarInitials } from '../../shared/chatLogic';
import type { ResetSessionResponseDto, SafetyNumberDto } from '../../shared/types';

interface SafetyModalProps {
  open: boolean;
  peerId: string | null;
  peerTitle: string;
  peerHandle?: string | null;
  verified: boolean;
  isBlocked: boolean;
  hasIdentityMismatch: boolean;
  onClose: () => void;
  onFetchSafetyNumber: (peerId: string) => Promise<SafetyNumberDto>;
  onToggleVerified: (peerId: string, verified: boolean) => Promise<void>;
  onResetSession: (peerId: string) => Promise<ResetSessionResponseDto>;
  onToggleBlocked: (peerId: string, block: boolean) => Promise<void>;
  onCopy: (text: string) => Promise<void>;
}

function avatarBg(seed: string): React.CSSProperties {
  const hue = avatarHue(seed);
  return {
    background: `linear-gradient(135deg, hsl(${hue}, 64%, 52%), hsl(${(hue + 28) % 360}, 66%, 40%))`
  };
}

export const SafetyModal: React.FC<SafetyModalProps> = ({
  open,
  peerId,
  peerTitle,
  peerHandle,
  verified,
  isBlocked,
  hasIdentityMismatch,
  onClose,
  onFetchSafetyNumber,
  onToggleVerified,
  onResetSession,
  onToggleBlocked,
  onCopy
}) => {
  const [safety, setSafety] = useState<SafetyNumberDto | null>(null);
  const [loading, setLoading] = useState(false);
  const [toggling, setToggling] = useState(false);
  const [resetting, setResetting] = useState(false);
  const [confirmReset, setConfirmReset] = useState(false);
  const [blocking, setBlocking] = useState(false);
  const [copied, setCopied] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const loadSafety = useCallback(
    async (targetPeerId: string) => {
      setLoading(true);
      setError(null);
      try {
        const res = await onFetchSafetyNumber(targetPeerId);
        setSafety(res);
      } catch (err) {
        setError(err instanceof Error ? err.message : 'Could not load safety code.');
      } finally {
        setLoading(false);
      }
    },
    [onFetchSafetyNumber]
  );

  useEffect(() => {
    if (!open || !peerId) {
      return;
    }
    setSafety(null);
    setConfirmReset(false);
    setNotice(null);
    setError(null);
    setCopied(false);
    void loadSafety(peerId);
  }, [open, peerId, loadSafety]);

  if (!open || !peerId) {
    return null;
  }

  const handleCopy = async () => {
    if (!safety) {
      return;
    }
    await onCopy(safety.safetyNumber);
    setCopied(true);
    setTimeout(() => setCopied(false), 1600);
  };

  const handleVerifyToggle = async () => {
    setToggling(true);
    setError(null);
    setNotice(null);
    try {
      await onToggleVerified(peerId, !verified);
      setSafety((prev) => (prev ? { ...prev, verified: !verified } : prev));
      setNotice(!verified ? `${peerTitle} marked as verified.` : 'Verification removed.');
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not update verification.');
    } finally {
      setToggling(false);
    }
  };

  const handleReset = async () => {
    if (!hasIdentityMismatch && !confirmReset) {
      setConfirmReset(true);
      return;
    }
    setConfirmReset(false);
    setResetting(true);
    setError(null);
    setNotice(null);
    try {
      const res = await onResetSession(peerId);
      await loadSafety(peerId);
      setNotice(
        res.rescheduledOutboxCount > 0
          ? `Session refreshed — sending ${res.rescheduledOutboxCount} waiting message(s).`
          : 'Encryption session reset cleanly.'
      );
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not reset encryption session.');
    } finally {
      setResetting(false);
    }
  };

  const handleBlockToggle = async () => {
    setBlocking(true);
    setError(null);
    setNotice(null);
    try {
      await onToggleBlocked(peerId, !isBlocked);
      setNotice(!isBlocked ? `${peerTitle} has been blocked.` : `${peerTitle} has been unblocked.`);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not update block status.');
    } finally {
      setBlocking(false);
    }
  };

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal-card modal-wide" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header">
          <div className="safety-header-user">
            <div className="avatar md" style={avatarBg(peerTitle)}>
              {avatarInitials(peerTitle)}
            </div>
            <div>
              <div className="safety-header-name-row">
                <h2>{peerTitle}</h2>
                <span className={`status-badge ${verified ? 'good' : 'warn'}`}>
                  {verified ? 'Verified' : 'Unverified'}
                </span>
              </div>
              {peerHandle && <div className="modal-subtitle">{peerHandle}</div>}
            </div>
          </div>
          <button type="button" className="icon-btn" aria-label="Close" onClick={onClose}>
            ✕
          </button>
        </div>

        {hasIdentityMismatch && (
          <div className="inline-alert error alert-column" role="alert">
            <strong>{peerTitle}&apos;s safety code changed</strong>
            <span>
              This usually happens when someone reinstalls the app on a new device. Messages are
              paused until you confirm and accept the new code.
            </span>
            <div>
              <button
                type="button"
                className="btn-primary btn-sm"
                disabled={resetting}
                onClick={() => void handleReset()}
              >
                {resetting ? 'Updating…' : 'Accept New Safety Code & Resume Chat'}
              </button>
            </div>
          </div>
        )}

        <p className="modal-copy">
          Compare this 60-digit safety code with <strong>{peerTitle}</strong> in person or on a
          phone call to be sure your messages are completely private.
        </p>

        {loading ? (
          <div className="modal-status-line muted">Loading safety code…</div>
        ) : safety ? (
          <div className="safety-grid mono" aria-label="60-digit safety code">
            {safety.groups.map((grp, idx) => (
              <div key={idx} className="safety-cell">
                {grp}
              </div>
            ))}
          </div>
        ) : null}

        <div className="safety-primary-actions">
          <button type="button" className="btn-secondary" disabled={!safety} onClick={() => void handleCopy()}>
            {copied ? 'Copied Code ✓' : 'Copy Code'}
          </button>
          <button
            type="button"
            className={verified ? 'btn-secondary' : 'btn-primary'}
            disabled={toggling || loading}
            onClick={() => void handleVerifyToggle()}
          >
            {toggling ? 'Saving…' : verified ? 'Remove Verification' : '✓ Mark as Verified'}
          </button>
        </div>

        {error && (
          <div className="inline-alert error" role="alert">
            {error}
          </div>
        )}
        {notice && (
          <div className="inline-alert success" role="status">
            {notice}
          </div>
        )}

        <div className="divider" />

        <div className="modal-footer modal-footer-split">
          <div className="footer-left-actions">
            <button
              type="button"
              className="btn-danger-ghost btn-sm"
              disabled={blocking}
              onClick={() => void handleBlockToggle()}
            >
              {blocking ? 'Saving…' : isBlocked ? `Unblock ${peerTitle}` : `Block ${peerTitle}`}
            </button>
            <button
              type="button"
              className="btn-ghost btn-sm"
              disabled={resetting}
              onClick={() => void handleReset()}
            >
              {resetting
                ? 'Resetting…'
                : confirmReset
                  ? 'Confirm Reset'
                  : 'Reset Encryption Session'}
            </button>
            {confirmReset && (
              <button type="button" className="btn-ghost btn-sm" onClick={() => setConfirmReset(false)}>
                Cancel
              </button>
            )}
          </div>
          <button type="button" className="btn-ghost btn-sm" onClick={onClose}>
            Done
          </button>
        </div>
      </div>
    </div>
  );
};
