import React, { useCallback, useEffect, useState } from 'react';
import { shortPeerId } from '../../shared/chatLogic';
import type { ConnectedPeerDto, ResetSessionResponseDto, SafetyNumberDto } from '../../shared/types';

interface SecurityModalProps {
  open: boolean;
  peerId: string | null;
  peerTitle: string;
  verified: boolean;
  isBlocked: boolean;
  hasIdentityMismatch: boolean;
  peerRouteStatus: ConnectedPeerDto | null;
  onClose: () => void;
  onFetchSafetyNumber: (peerId: string) => Promise<SafetyNumberDto>;
  onToggleVerified: (peerId: string, verified: boolean) => Promise<void>;
  onResetSession: (peerId: string) => Promise<ResetSessionResponseDto>;
  onToggleBlocked: (peerId: string, block: boolean) => Promise<void>;
  onCopy: (text: string) => Promise<void>;
}

export const SecurityModal: React.FC<SecurityModalProps> = ({
  open,
  peerId,
  peerTitle,
  verified,
  isBlocked,
  hasIdentityMismatch,
  peerRouteStatus,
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
  const [confirmingReset, setConfirmingReset] = useState(false);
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
        setError(err instanceof Error ? err.message : String(err));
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
    setConfirmingReset(false);
    setNotice(null);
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

  const handleVerifyClick = async () => {
    setToggling(true);
    setError(null);
    setNotice(null);
    try {
      await onToggleVerified(peerId, !verified);
      setSafety((prev) => (prev ? { ...prev, verified: !verified } : prev));
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setToggling(false);
    }
  };

  const handleResetClick = async () => {
    if (!hasIdentityMismatch && !confirmingReset) {
      setConfirmingReset(true);
      return;
    }
    setConfirmingReset(false);
    setResetting(true);
    setError(null);
    setNotice(null);
    try {
      const res = await onResetSession(peerId);
      await loadSafety(peerId);
      setNotice(
        res.rescheduledOutboxCount > 0
          ? `Session reset — re-queued ${res.rescheduledOutboxCount} held message(s) for delivery.`
          : 'Session reset — fresh PQXDH handshake will occur on the next message.'
      );
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setResetting(false);
    }
  };

  const handleBlockClick = async () => {
    setBlocking(true);
    setError(null);
    setNotice(null);
    try {
      await onToggleBlocked(peerId, !isBlocked);
      setNotice(!isBlocked ? 'Peer blocked. Incoming frames are dropped pre-decrypt.' : 'Peer unblocked.');
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBlocking(false);
    }
  };

  const pathLabel =
    peerRouteStatus?.pathStatus === 'DIRECT'
      ? 'Direct P2P (Noise TCP)'
      : peerRouteStatus?.pathStatus === 'RELAYED'
        ? 'Encrypted via Relay'
        : peerRouteStatus?.hasSession
          ? 'Session Active'
          : 'No Session Established Yet';

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal-card modal-card-wide" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header-row">
          <div>
            <h3>Verify Safety Number with {peerTitle}</h3>
            <div className="mono peer-id-chip">{shortPeerId(peerId)}</div>
          </div>
          <div style={{ display: 'flex', gap: 6 }}>
            {isBlocked && <span className="blocked-chip">Blocked</span>}
            <span className={`verify-pill ${verified ? 'verified' : 'unverified'}`}>
              {verified ? '✓ Verified' : 'Unverified'}
            </span>
          </div>
        </div>

        {hasIdentityMismatch && (
          <div className="security-alert-card" role="alert">
            <div style={{ fontWeight: 600 }}>Identity Key Changed (UNTRUSTED_IDENTITY)</div>
            <div>
              This contact&apos;s Signal identity key no longer matches what was previously trusted
              (for example, they reinstalled their node). Outbound messages are held for your
              protection until you reset the session and verify their new safety number.
            </div>
            <div>
              <button
                type="button"
                className="primary"
                disabled={resetting}
                onClick={() => void handleResetClick()}
              >
                {resetting ? 'Resetting Session…' : 'Trust New Identity & Reset Session'}
              </button>
            </div>
          </div>
        )}

        <p className="modal-lead">
          Compare these 60 digits with <strong>{peerTitle}</strong> over a trusted channel (in person or voice call).
          If every group matches, no relay or network intermediary has substituted keys.
        </p>

        {loading ? (
          <div className="resolving-text">Computing iterated SHA-512 safety fingerprint…</div>
        ) : safety ? (
          <>
            <div className="safety-grid mono" aria-label="60-digit safety number">
              {safety.groups.map((grp, idx) => (
                <div key={idx} className="safety-cell">
                  {grp}
                </div>
              ))}
            </div>

            <div className="security-meta-grid">
              <div className="security-meta-item">
                <span className="meta-label">Cryptographic Binding</span>
                <span className="meta-val">
                  {safety.signalIdentityBound
                    ? 'Ed25519 Peer ID + Signal PQXDH Identity Bound'
                    : 'Ed25519 Network Identity (send first message to bind session)'}
                </span>
              </div>
              <div className="security-meta-item">
                <span className="meta-label">Transport Path</span>
                <span className="meta-val">{pathLabel}</span>
              </div>
              <div className="security-meta-item full-span">
                <span className="meta-label">Peer ID</span>
                <span className="meta-val mono">{peerId}</span>
              </div>
            </div>
          </>
        ) : null}

        {error && (
          <div className="error-text" role="alert">
            {error}
          </div>
        )}
        {notice && (
          <div className="notice-text" role="status">
            {notice}
          </div>
        )}

        <div className="section-divider" />

        <div className="modal-actions" style={{ justifyContent: 'space-between', flexWrap: 'wrap' }}>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <button
              type="button"
              className="btn-danger-ghost"
              disabled={blocking}
              onClick={() => void handleBlockClick()}
            >
              {blocking ? 'Saving…' : isBlocked ? 'Unblock Peer' : 'Block Peer'}
            </button>
            <button
              type="button"
              disabled={resetting}
              onClick={() => void handleResetClick()}
            >
              {resetting
                ? 'Resetting…'
                : confirmingReset
                  ? 'Confirm Session Reset'
                  : 'Reset Session'}
            </button>
            {confirmingReset && (
              <button type="button" onClick={() => setConfirmingReset(false)}>
                Keep Current
              </button>
            )}
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <button type="button" disabled={!safety} onClick={() => void handleCopy()}>
              {copied ? 'Copied 60 Digits ✓' : 'Copy'}
            </button>
            <button
              type="button"
              className={verified ? '' : 'primary'}
              disabled={toggling || loading}
              onClick={() => void handleVerifyClick()}
            >
              {toggling ? 'Saving…' : verified ? 'Mark Unverified' : '✓ Mark Verified'}
            </button>
            <button type="button" onClick={onClose}>
              Done
            </button>
          </div>
        </div>
      </div>
    </div>
  );
};
