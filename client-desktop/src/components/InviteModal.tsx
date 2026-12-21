import React, { useEffect, useState } from 'react';
import type { IdentityDto, InviteInfoDto, NetworkStatusDto } from '../../shared/types';

interface InviteModalProps {
  open: boolean;
  identity: IdentityDto | null;
  inviteInfo: InviteInfoDto | null;
  networkStatus: NetworkStatusDto | null;
  onRefreshInvite: () => Promise<void>;
  onSaveHandle: (handle: string | null) => Promise<void>;
  onClose: () => void;
  onCopy: (text: string) => Promise<void>;
}

type CopiedKey = 'invite' | 'deepLink' | 'handle' | 'handleRelay' | 'handleLink' | 'peer' | 'relay';

export const InviteModal: React.FC<InviteModalProps> = ({
  open,
  identity,
  inviteInfo,
  networkStatus,
  onRefreshInvite,
  onSaveHandle,
  onClose,
  onCopy
}) => {
  const [copiedField, setCopiedField] = useState<CopiedKey | null>(null);
  const [refreshing, setRefreshing] = useState(false);
  const [handleInput, setHandleInput] = useState('');
  const [savingHandle, setSavingHandle] = useState(false);
  const [handleError, setHandleError] = useState<string | null>(null);
  const [handleNotice, setHandleNotice] = useState<string | null>(null);

  const activeHandle = identity?.handle ?? inviteInfo?.handle ?? null;

  useEffect(() => {
    if (open) {
      setHandleInput(activeHandle ?? '');
      setHandleError(null);
      setHandleNotice(null);
    }
  }, [open, activeHandle]);

  if (!open) {
    return null;
  }

  const copyValue = async (field: CopiedKey, value: string | null | undefined) => {
    if (!value) {
      return;
    }
    await onCopy(value);
    setCopiedField(field);
    setTimeout(() => setCopiedField(null), 1500);
  };

  const handleRefresh = async () => {
    setRefreshing(true);
    try {
      await onRefreshInvite();
    } finally {
      setRefreshing(false);
    }
  };

  const submitHandle = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = handleInput.trim();
    setHandleError(null);
    setHandleNotice(null);
    setSavingHandle(true);
    try {
      await onSaveHandle(trimmed.length > 0 ? trimmed : null);
      setHandleNotice(trimmed.length > 0 ? `Claimed handle ${trimmed.startsWith('@') ? trimmed.toLowerCase() : '@' + trimmed.toLowerCase()}.` : 'Cleared handle.');
    } catch (err) {
      setHandleError(err instanceof Error ? err.message : String(err));
    } finally {
      setSavingHandle(false);
    }
  };

  const clearHandle = async () => {
    setHandleError(null);
    setHandleNotice(null);
    setSavingHandle(true);
    try {
      await onSaveHandle(null);
      setHandleInput('');
      setHandleNotice('Handle cleared.');
    } catch (err) {
      setHandleError(err instanceof Error ? err.message : String(err));
    } finally {
      setSavingHandle(false);
    }
  };

  const lastPublishedText = networkStatus?.lastDiscoveryPublishAt
    ? new Date(networkStatus.lastDiscoveryPublishAt).toLocaleTimeString()
    : 'Not published yet';

  const handleWithRelay =
    activeHandle && networkStatus?.activeRelay
      ? `${activeHandle}@${networkStatus.activeRelay}`
      : null;

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal-card modal-card-wide" onClick={(e) => e.stopPropagation()}>
        <h3>Identity, Shareable Invite & Network Diagnostics</h3>

        <form className="field" onSubmit={submitHandle}>
          <label htmlFor="claim-handle-input">Human @handle Directory (3–32 letters, digits, underscores)</label>
          <div style={{ display: 'flex', gap: 8 }}>
            <input
              id="claim-handle-input"
              style={{ flex: 1 }}
              value={handleInput}
              disabled={savingHandle}
              onChange={(e) => {
                setHandleInput(e.target.value);
                if (handleError) {
                  setHandleError(null);
                }
              }}
              placeholder="@alice"
            />
            <button type="submit" className="primary" disabled={savingHandle}>
              {savingHandle ? 'Saving…' : activeHandle ? 'Update @handle' : 'Claim @handle'}
            </button>
            {activeHandle && (
              <button
                type="button"
                className="btn-danger-ghost"
                disabled={savingHandle}
                onClick={() => void clearHandle()}
              >
                Clear
              </button>
            )}
          </div>
          {handleError && <div className="error-text">{handleError}</div>}
          {handleNotice && <div className="notice-text">{handleNotice}</div>}

          {activeHandle && (
            <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap', marginTop: 4 }}>
              <button
                type="button"
                className="btn-compact"
                onClick={() => void copyValue('handle', activeHandle)}
              >
                {copiedField === 'handle' ? 'Copied ✓' : `Copy ${activeHandle}`}
              </button>
              {handleWithRelay && (
                <button
                  type="button"
                  className="btn-compact"
                  onClick={() => void copyValue('handleRelay', handleWithRelay)}
                >
                  {copiedField === 'handleRelay' ? 'Copied @handle@relay ✓' : 'Copy @handle@relay'}
                </button>
              )}
              {inviteInfo?.handleLink && (
                <button
                  type="button"
                  className="btn-compact"
                  onClick={() => void copyValue('handleLink', inviteInfo.handleLink)}
                >
                  {copiedField === 'handleLink' ? 'Copied p2pchat://u/… ✓' : 'Copy Handle Link'}
                </button>
              )}
            </div>
          )}
        </form>

        <div className="field">
          <label>Shareable Invite Code (embeds Peer ID + active relay + display name)</label>
          <div className="hint-box mono" style={{ wordBreak: 'break-all' }}>
            {inviteInfo?.inviteCode ?? 'Not available'}
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <button
              type="button"
              className="primary"
              disabled={!inviteInfo?.inviteCode}
              onClick={() => void copyValue('invite', inviteInfo?.inviteCode)}
            >
              {copiedField === 'invite' ? 'Copied Invite Code ✓' : 'Copy Invite Code'}
            </button>
            <button
              type="button"
              disabled={!inviteInfo?.deepLink}
              onClick={() => void copyValue('deepLink', inviteInfo?.deepLink)}
            >
              {copiedField === 'deepLink' ? 'Copied Deep Link ✓' : 'Copy Deep Link'}
            </button>
            <button type="button" disabled={refreshing} onClick={() => void handleRefresh()}>
              {refreshing ? 'Refreshing…' : 'Refresh'}
            </button>
          </div>
        </div>

        <div className="security-meta-grid">
          <div className="security-meta-item">
            <span className="meta-label">Relay State</span>
            <span className="meta-val">
              {networkStatus?.relayState ?? (networkStatus?.relayConnected ? 'CONNECTED' : 'NONE_CONFIGURED')}
            </span>
          </div>
          <div className="security-meta-item">
            <span className="meta-label">Last Signed Discovery Publish</span>
            <span className="meta-val">{lastPublishedText}</span>
          </div>
          <div className="security-meta-item full-span">
            <span className="meta-label">Active Relay Multiaddr</span>
            <div style={{ display: 'flex', justifyContent: 'space-between', gap: 8, alignItems: 'center' }}>
              <span className="meta-val mono" style={{ wordBreak: 'break-all' }}>
                {networkStatus?.activeRelay ?? 'None configured (Direct LAN / IP mode)'}
              </span>
              {networkStatus?.activeRelay && (
                <button
                  type="button"
                  className="btn-compact"
                  onClick={() => void copyValue('relay', networkStatus.activeRelay)}
                >
                  {copiedField === 'relay' ? 'Copied ✓' : 'Copy'}
                </button>
              )}
            </div>
          </div>
          <div className="security-meta-item full-span">
            <span className="meta-label">Your Canonical Peer ID</span>
            <div style={{ display: 'flex', justifyContent: 'space-between', gap: 8, alignItems: 'center' }}>
              <span className="meta-val mono" style={{ wordBreak: 'break-all' }}>
                {identity?.peerId ?? networkStatus?.peerId ?? 'Unavailable'}
              </span>
              <button
                type="button"
                className="btn-compact"
                onClick={() => void copyValue('peer', identity?.peerId ?? networkStatus?.peerId)}
              >
                {copiedField === 'peer' ? 'Copied ✓' : 'Copy'}
              </button>
            </div>
          </div>
        </div>

        <div className="field">
          <label>Local libp2p Listen Multiaddrs</label>
          <div className="hint-box mono">
            {networkStatus && networkStatus.listenAddresses.length > 0
              ? networkStatus.listenAddresses.join('\n')
              : 'None reported'}
          </div>
        </div>

        <div className="modal-actions">
          <button type="button" onClick={onClose}>
            Close
          </button>
        </div>
      </div>
    </div>
  );
};
