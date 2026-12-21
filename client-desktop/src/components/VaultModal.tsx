import React, { useEffect, useState } from 'react';
import { shortPeerId } from '../../shared/chatLogic';
import type {
  BlockedPeerDto,
  ContactDto,
  NetworkStatusDto,
  VaultStatusDto
} from '../../shared/types';

interface VaultModalProps {
  open: boolean;
  mode: 'unlock' | 'settings';
  vaultStatus: VaultStatusDto | null;
  networkStatus: NetworkStatusDto | null;
  blockedPeers: BlockedPeerDto[];
  contacts: ContactDto[];
  onUnlock: (passphrase: string) => Promise<void>;
  onSetPassphrase: (currentPassphrase: string | null, newPassphrase: string | null) => Promise<void>;
  onUnblockPeer: (peerId: string) => Promise<void>;
  onOpenConnectSettings: () => void;
  onClose: () => void;
}

const MIN_PASSPHRASE_LEN = 8;

export const VaultModal: React.FC<VaultModalProps> = ({
  open,
  mode,
  vaultStatus,
  networkStatus,
  blockedPeers,
  contacts,
  onUnlock,
  onSetPassphrase,
  onUnblockPeer,
  onOpenConnectSettings,
  onClose
}) => {
  const [unlockPassphrase, setUnlockPassphrase] = useState('');
  const [currentPassphrase, setCurrentPassphrase] = useState('');
  const [newPassphrase, setNewPassphrase] = useState('');
  const [confirmPassphrase, setConfirmPassphrase] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [removing, setRemoving] = useState(false);
  const [unblockingId, setUnblockingId] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  useEffect(() => {
    if (open) {
      setUnlockPassphrase('');
      setCurrentPassphrase('');
      setNewPassphrase('');
      setConfirmPassphrase('');
      setError(null);
      setNotice(null);
      setSubmitting(false);
      setRemoving(false);
    }
  }, [open, mode]);

  if (!open) {
    return null;
  }

  if (mode === 'unlock') {
    const handleUnlockSubmit = async (e: React.FormEvent) => {
      e.preventDefault();
      if (!unlockPassphrase) {
        setError('Enter your vault passphrase to unlock this node.');
        return;
      }
      setError(null);
      setSubmitting(true);
      try {
        await onUnlock(unlockPassphrase);
      } catch (err) {
        setError(err instanceof Error ? err.message : String(err));
      } finally {
        setSubmitting(false);
      }
    };

    return (
      <div className="modal-backdrop">
        <form className="modal-card onboarding-card" onSubmit={handleUnlockSubmit}>
          <div className="onboarding-badge">Key Vault Locked</div>
          <h3>Unlock Your Local Vault</h3>
          <p className="modal-lead">
            <strong>{networkStatus?.displayName || 'Your local node'}</strong>
            {networkStatus?.peerId ? (
              <>
                {' '}
                (<span className="mono">{shortPeerId(networkStatus.peerId)}</span>)
              </>
            ) : null}{' '}
            is protected by a PBKDF2-SHA256 + AES-256-GCM passphrase. Enter it below to decrypt your
            identity keys and start the P2P runtime.
          </p>

          <div className="field">
            <label htmlFor="vault-unlock-passphrase">Vault Passphrase</label>
            <input
              id="vault-unlock-passphrase"
              type="password"
              value={unlockPassphrase}
              disabled={submitting}
              onChange={(e) => {
                setUnlockPassphrase(e.target.value);
                if (error) {
                  setError(null);
                }
              }}
              placeholder="Enter passphrase…"
              autoFocus
            />
          </div>

          {error && (
            <div className="error-text" role="alert">
              {error}
            </div>
          )}

          <div className="modal-actions" style={{ justifyContent: 'space-between' }}>
            <button type="button" onClick={onOpenConnectSettings} disabled={submitting}>
              Switch Daemon…
            </button>
            <button type="submit" className="primary" disabled={submitting}>
              {submitting ? 'Unlocking…' : 'Unlock Vault & Start Node'}
            </button>
          </div>
        </form>
      </div>
    );
  }

  const protectedNow = Boolean(vaultStatus?.passphraseProtected);
  const contactsByPeer = new Map<string, ContactDto>();
  for (const c of contacts) {
    contactsByPeer.set(c.peerId, c);
  }

  const handleSavePassphrase = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    setNotice(null);

    if (protectedNow && !currentPassphrase) {
      setError('Enter your current passphrase before changing it.');
      return;
    }
    if (newPassphrase.length < MIN_PASSPHRASE_LEN) {
      setError(`New passphrase must be at least ${MIN_PASSPHRASE_LEN} characters.`);
      return;
    }
    if (newPassphrase !== confirmPassphrase) {
      setError('New passphrase and confirmation do not match.');
      return;
    }

    setSubmitting(true);
    try {
      await onSetPassphrase(protectedNow ? currentPassphrase : null, newPassphrase);
      setCurrentPassphrase('');
      setNewPassphrase('');
      setConfirmPassphrase('');
      setNotice(protectedNow ? 'Vault passphrase updated.' : 'Vault passphrase enabled.');
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setSubmitting(false);
    }
  };

  const handleRemovePassphrase = async () => {
    setError(null);
    setNotice(null);
    if (!currentPassphrase) {
      setError('Enter your current passphrase to remove passphrase protection.');
      return;
    }
    setRemoving(true);
    try {
      await onSetPassphrase(currentPassphrase, '');
      setCurrentPassphrase('');
      setNewPassphrase('');
      setConfirmPassphrase('');
      setNotice('Vault passphrase removed (now protected by OS owner-only file ACLs).');
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setRemoving(false);
    }
  };

  const handleUnblock = async (peerId: string) => {
    setError(null);
    setNotice(null);
    setUnblockingId(peerId);
    try {
      await onUnblockPeer(peerId);
      setNotice(`Unblocked ${shortPeerId(peerId)}.`);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setUnblockingId(null);
    }
  };

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal-card modal-card-wide" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header-row">
          <h3>Vault & Privacy</h3>
          <span className={`verify-pill ${protectedNow ? 'verified' : 'unverified'}`}>
            {protectedNow ? '🔒 Passphrase Protected' : 'Unlocked (OS ACLs)'}
          </span>
        </div>

        <div className="security-meta-item">
          <span className="meta-label">At-Rest Key Vault Protection</span>
          <span className="meta-val">
            {protectedNow
              ? 'Protected (PBKDF2-SHA256 + AES-256-GCM)'
              : 'Unlocked (OS Owner-Only File ACLs)'}
          </span>
        </div>

        <form onSubmit={handleSavePassphrase} style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
          {protectedNow && (
            <div className="field">
              <label htmlFor="vault-current-pass">Current Passphrase</label>
              <input
                id="vault-current-pass"
                type="password"
                value={currentPassphrase}
                disabled={submitting || removing}
                onChange={(e) => setCurrentPassphrase(e.target.value)}
                placeholder="Enter current passphrase"
              />
            </div>
          )}

          <div className="field">
            <label htmlFor="vault-new-pass">
              {protectedNow ? 'New Passphrase (min 8 chars)' : 'Set Passphrase (min 8 chars)'}
            </label>
            <input
              id="vault-new-pass"
              type="password"
              value={newPassphrase}
              disabled={submitting || removing}
              onChange={(e) => setNewPassphrase(e.target.value)}
              placeholder="At least 8 characters"
            />
          </div>

          <div className="field">
            <label htmlFor="vault-confirm-pass">Confirm New Passphrase</label>
            <input
              id="vault-confirm-pass"
              type="password"
              value={confirmPassphrase}
              disabled={submitting || removing}
              onChange={(e) => setConfirmPassphrase(e.target.value)}
              placeholder="Re-enter new passphrase"
            />
          </div>

          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <button type="submit" className="primary" disabled={submitting || removing}>
              {submitting
                ? 'Saving…'
                : protectedNow
                  ? 'Change Passphrase'
                  : 'Enable Passphrase'}
            </button>
            {protectedNow && (
              <button
                type="button"
                className="btn-danger-ghost"
                disabled={submitting || removing}
                onClick={() => void handleRemovePassphrase()}
              >
                {removing ? 'Removing…' : 'Remove Passphrase'}
              </button>
            )}
          </div>
        </form>

        <div className="section-divider" />

        <div className="field">
          <label>Blocked Peers ({blockedPeers.length})</label>
          {blockedPeers.length === 0 ? (
            <div className="hint-box">No blocked peers.</div>
          ) : (
            <div className="blocked-list">
              {blockedPeers.map((bp) => {
                const contact = contactsByPeer.get(bp.peerId);
                return (
                  <div key={bp.peerId} className="blocked-row">
                    <div className="blocked-info">
                      <div className="blocked-name">
                        {contact?.displayName || shortPeerId(bp.peerId)}
                      </div>
                      <div className="blocked-meta mono">
                        {shortPeerId(bp.peerId)}
                        {bp.reason ? ` • ${bp.reason}` : ''}
                        {bp.blockedAt ? ` • ${new Date(bp.blockedAt).toLocaleDateString()}` : ''}
                      </div>
                    </div>
                    <button
                      type="button"
                      className="btn-compact"
                      disabled={unblockingId === bp.peerId}
                      onClick={() => void handleUnblock(bp.peerId)}
                    >
                      {unblockingId === bp.peerId ? 'Unblocking…' : 'Unblock'}
                    </button>
                  </div>
                );
              })}
            </div>
          )}
        </div>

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

        <div className="modal-actions">
          <button type="button" onClick={onClose}>
            Close
          </button>
        </div>
      </div>
    </div>
  );
};
