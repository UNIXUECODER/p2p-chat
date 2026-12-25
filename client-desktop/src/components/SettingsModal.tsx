import React, { useEffect, useMemo, useState } from 'react';
import { avatarHue, avatarInitials, friendlyThreadTitle } from '../../shared/chatLogic';
import type {
  BlockedPeerDto,
  ContactDto,
  IdentityDto,
  VaultStatusDto
} from '../../shared/types';

interface SettingsModalProps {
  open: boolean;
  identity: IdentityDto | null;
  vaultStatus: VaultStatusDto | null;
  blockedPeers: BlockedPeerDto[];
  contacts: ContactDto[];
  onSaveHandle: (handle: string) => Promise<void>;
  onSetPassphrase: (currentPassphrase: string | null, newPassphrase: string) => Promise<void>;
  onUnblockPeer: (peerId: string) => Promise<void>;
  onCopy: (text: string) => Promise<void>;
  onClose: () => void;
}

type SettingsTab = 'profile' | 'security' | 'blocked';
const USERNAME_PATTERN = /^[a-z0-9][a-z0-9_]{2,31}$/;
const MIN_PASSPHRASE_LEN = 8;

function sanitizeUsername(raw: string): string {
  return raw.replace(/^@+/, '').toLowerCase().replace(/[^a-z0-9_]/g, '').slice(0, 32);
}

function avatarBg(seed: string): React.CSSProperties {
  const hue = avatarHue(seed);
  return {
    background: `linear-gradient(135deg, hsl(${hue}, 64%, 52%), hsl(${(hue + 28) % 360}, 66%, 40%))`
  };
}

export const SettingsModal: React.FC<SettingsModalProps> = ({
  open,
  identity,
  vaultStatus,
  blockedPeers,
  contacts,
  onSaveHandle,
  onSetPassphrase,
  onUnblockPeer,
  onCopy,
  onClose
}) => {
  const [tab, setTab] = useState<SettingsTab>('profile');
  const [handleInput, setHandleInput] = useState('');
  const [savingHandle, setSavingHandle] = useState(false);
  const [copiedHandle, setCopiedHandle] = useState(false);

  const [currentPassphrase, setCurrentPassphrase] = useState('');
  const [newPassphrase, setNewPassphrase] = useState('');
  const [confirmPassphrase, setConfirmPassphrase] = useState('');
  const [showPass, setShowPass] = useState(false);
  const [savingPass, setSavingPass] = useState(false);

  const [unblockingId, setUnblockingId] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const currentHandle = identity?.handle ?? null;
  const protectedNow = Boolean(vaultStatus?.passphraseProtected);

  useEffect(() => {
    if (open) {
      setTab('profile');
      setHandleInput(currentHandle ? sanitizeUsername(currentHandle) : '');
      setCurrentPassphrase('');
      setNewPassphrase('');
      setConfirmPassphrase('');
      setShowPass(false);
      setError(null);
      setNotice(null);
      setCopiedHandle(false);
    }
  }, [open, currentHandle]);

  const contactsByPeer = useMemo(() => {
    const map = new Map<string, ContactDto>();
    for (const c of contacts) {
      map.set(c.peerId, c);
    }
    return map;
  }, [contacts]);

  if (!open) {
    return null;
  }

  const switchTab = (next: SettingsTab) => {
    setTab(next);
    setError(null);
    setNotice(null);
  };

  const handleCopyUsername = async () => {
    if (!currentHandle) {
      return;
    }
    await onCopy(currentHandle);
    setCopiedHandle(true);
    setTimeout(() => setCopiedHandle(false), 1500);
  };

  const submitHandle = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    setNotice(null);
    const clean = sanitizeUsername(handleInput);
    if (!USERNAME_PATTERN.test(clean)) {
      setError('Username must be 3–32 lowercase letters, numbers, or underscores.');
      return;
    }
    setSavingHandle(true);
    try {
      await onSaveHandle(clean);
      setNotice(`Your username is now @${clean}.`);
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not update username.');
    } finally {
      setSavingHandle(false);
    }
  };

  const submitPassphrase = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    setNotice(null);
    if (protectedNow && !currentPassphrase) {
      setError('Enter your current passphrase.');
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
    setSavingPass(true);
    try {
      await onSetPassphrase(protectedNow ? currentPassphrase : null, newPassphrase);
      setCurrentPassphrase('');
      setNewPassphrase('');
      setConfirmPassphrase('');
      setNotice(protectedNow ? 'Passphrase updated.' : 'Passphrase enabled.');
    } catch (err) {
      setError(
        err instanceof Error && err.message.toLowerCase().includes('incorrect')
          ? 'Current passphrase is incorrect.'
          : err instanceof Error
            ? err.message
            : 'Could not update passphrase.'
      );
    } finally {
      setSavingPass(false);
    }
  };

  const handleUnblock = async (peerId: string) => {
    setError(null);
    setNotice(null);
    setUnblockingId(peerId);
    try {
      await onUnblockPeer(peerId);
      setNotice('User unblocked.');
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Could not unblock user.');
    } finally {
      setUnblockingId(null);
    }
  };

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal-card modal-wide" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header">
          <h2>Settings</h2>
          <button type="button" className="icon-btn" aria-label="Close" onClick={onClose}>
            ✕
          </button>
        </div>

        <div className="segmented-tabs" role="tablist">
          <button
            type="button"
            role="tab"
            aria-selected={tab === 'profile'}
            className={tab === 'profile' ? 'active' : ''}
            onClick={() => switchTab('profile')}
          >
            Profile
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={tab === 'security'}
            className={tab === 'security' ? 'active' : ''}
            onClick={() => switchTab('security')}
          >
            Security
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={tab === 'blocked'}
            className={tab === 'blocked' ? 'active' : ''}
            onClick={() => switchTab('blocked')}
          >
            Blocked ({blockedPeers.length})
          </button>
        </div>

        {tab === 'profile' && (
          <div className="settings-section">
            <div className="profile-summary-card">
              <div className="avatar md" style={avatarBg(identity?.displayName ?? 'P2P')}>
                {avatarInitials(identity?.displayName ?? 'P2P')}
              </div>
              <div className="profile-summary-meta">
                <div className="profile-summary-name">{identity?.displayName ?? 'Your Account'}</div>
                <div className="profile-summary-handle">
                  {currentHandle ?? 'No username set yet'}
                </div>
              </div>
              {currentHandle && (
                <button type="button" className="btn-secondary btn-sm" onClick={() => void handleCopyUsername()}>
                  {copiedHandle ? 'Copied ✓' : 'Copy'}
                </button>
              )}
            </div>

            <form className="settings-form" onSubmit={submitHandle}>
              <div className="field">
                <label htmlFor="settings-username">
                  {currentHandle ? 'Change @username' : 'Claim @username'}
                </label>
                <div className="input-prefix-wrap">
                  <span className="input-prefix" aria-hidden="true">
                    @
                  </span>
                  <input
                    id="settings-username"
                    value={handleInput}
                    disabled={savingHandle}
                    maxLength={32}
                    onChange={(e) => {
                      setHandleInput(sanitizeUsername(e.target.value));
                      setError(null);
                      setNotice(null);
                    }}
                    placeholder="your_username"
                  />
                </div>
                <span className="field-hint">
                  Friends find and message you using this username.
                </span>
              </div>
              <div>
                <button type="submit" className="btn-primary" disabled={savingHandle}>
                  {savingHandle ? 'Saving…' : currentHandle ? 'Update Username' : 'Claim Username'}
                </button>
              </div>
            </form>
          </div>
        )}

        {tab === 'security' && (
          <form className="settings-section settings-form" onSubmit={submitPassphrase}>
            <div className="security-status-card">
              <span className={`status-badge ${protectedNow ? 'good' : 'neutral'}`}>
                {protectedNow ? 'Passphrase Lock On' : 'Passphrase Lock Off'}
              </span>
              <p>
                Your passphrase protects your private chat keys on this device every time the app
                opens.
              </p>
            </div>

            {protectedNow && (
              <div className="field">
                <label htmlFor="sec-current-pass">Current Passphrase</label>
                <div className="input-suffix-wrap">
                  <input
                    id="sec-current-pass"
                    type={showPass ? 'text' : 'password'}
                    value={currentPassphrase}
                    disabled={savingPass}
                    onChange={(e) => setCurrentPassphrase(e.target.value)}
                    placeholder="Enter current passphrase"
                  />
                  <button
                    type="button"
                    className="input-inline-toggle"
                    onClick={() => setShowPass((v) => !v)}
                    tabIndex={-1}
                  >
                    {showPass ? 'Hide' : 'Show'}
                  </button>
                </div>
              </div>
            )}

            <div className="field">
              <label htmlFor="sec-new-pass">
                {protectedNow ? 'New Passphrase' : 'Set Passphrase'}
              </label>
              <input
                id="sec-new-pass"
                type={showPass ? 'text' : 'password'}
                value={newPassphrase}
                disabled={savingPass}
                onChange={(e) => setNewPassphrase(e.target.value)}
                placeholder="At least 8 characters"
              />
            </div>

            <div className="field">
              <label htmlFor="sec-confirm-pass">Confirm New Passphrase</label>
              <input
                id="sec-confirm-pass"
                type={showPass ? 'text' : 'password'}
                value={confirmPassphrase}
                disabled={savingPass}
                onChange={(e) => setConfirmPassphrase(e.target.value)}
                placeholder="Re-enter new passphrase"
              />
            </div>

            <div>
              <button type="submit" className="btn-primary" disabled={savingPass}>
                {savingPass
                  ? 'Saving…'
                  : protectedNow
                    ? 'Update Passphrase'
                    : 'Enable Passphrase'}
              </button>
            </div>
          </form>
        )}

        {tab === 'blocked' && (
          <div className="settings-section">
            {blockedPeers.length === 0 ? (
              <div className="empty-lookup-card">You haven&apos;t blocked anyone.</div>
            ) : (
              <div className="blocked-list">
                {blockedPeers.map((bp) => {
                  const contact = contactsByPeer.get(bp.peerId);
                  const title = friendlyThreadTitle(contact?.displayName, contact?.handle);
                  return (
                    <div key={bp.peerId} className="blocked-row">
                      <div className="avatar sm" style={avatarBg(title)}>
                        {avatarInitials(title)}
                      </div>
                      <div className="blocked-row-meta">
                        <div className="blocked-row-name">{title}</div>
                        <div className="blocked-row-sub">
                          {contact?.handle ? `${contact.handle} · ` : ''}
                          Blocked {new Date(bp.blockedAt).toLocaleDateString()}
                        </div>
                      </div>
                      <button
                        type="button"
                        className="btn-secondary btn-sm"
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
        )}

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

        <div className="modal-footer">
          <button type="button" className="btn-ghost" onClick={onClose}>
            Done
          </button>
        </div>
      </div>
    </div>
  );
};
