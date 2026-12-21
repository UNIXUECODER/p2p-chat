import React, { useEffect, useState } from 'react';
import { shortPeerId } from '../../shared/chatLogic';
import type { ConnectedPeerDto, SafetyNumberDto } from '../../shared/types';

interface SecurityModalProps {
  open: boolean;
  peerId: string | null;
  peerTitle: string;
  verified: boolean;
  peerRouteStatus: ConnectedPeerDto | null;
  onClose: () => void;
  onFetchSafetyNumber: (peerId: string) => Promise<SafetyNumberDto>;
  onToggleVerified: (peerId: string, verified: boolean) => Promise<void>;
  onCopy: (text: string) => Promise<void>;
}

export const SecurityModal: React.FC<SecurityModalProps> = ({
  open,
  peerId,
  peerTitle,
  verified,
  peerRouteStatus,
  onClose,
  onFetchSafetyNumber,
  onToggleVerified,
  onCopy
}) => {
  const [safety, setSafety] = useState<SafetyNumberDto | null>(null);
  const [loading, setLoading] = useState(false);
  const [toggling, setToggling] = useState(false);
  const [copied, setCopied] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!open || !peerId) {
      return;
    }
    let cancelled = false;
    setLoading(true);
    setError(null);
    setSafety(null);
    void onFetchSafetyNumber(peerId)
      .then((res) => {
        if (!cancelled) {
          setSafety(res);
        }
      })
      .catch((err) => {
        if (!cancelled) {
          setError(err instanceof Error ? err.message : String(err));
        }
      })
      .finally(() => {
        if (!cancelled) {
          setLoading(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [open, peerId, onFetchSafetyNumber]);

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
    try {
      await onToggleVerified(peerId, !verified);
      setSafety((prev) => (prev ? { ...prev, verified: !verified } : prev));
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setToggling(false);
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
          <span className={`verify-pill ${verified ? 'verified' : 'unverified'}`}>
            {verified ? '✓ Verified' : 'Unverified'}
          </span>
        </div>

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

        <div className="modal-actions" style={{ justifyContent: 'space-between' }}>
          <button type="button" disabled={!safety} onClick={() => void handleCopy()}>
            {copied ? 'Copied 60 Digits ✓' : 'Copy Safety Number'}
          </button>
          <div style={{ display: 'flex', gap: 8 }}>
            <button
              type="button"
              className={verified ? '' : 'primary'}
              disabled={toggling || loading}
              onClick={() => void handleVerifyClick()}
            >
              {toggling ? 'Saving…' : verified ? 'Mark as Unverified' : '✓ Mark Contact Verified'}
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
