import React, { useState } from 'react';
import type { IdentityDto, NetworkStatusDto } from '../../shared/types';

interface InviteModalProps {
  open: boolean;
  identity: IdentityDto | null;
  inviteCode: string | null;
  networkStatus: NetworkStatusDto | null;
  onRefreshInvite: () => Promise<void>;
  onClose: () => void;
  onCopy: (text: string) => Promise<void>;
}

export const InviteModal: React.FC<InviteModalProps> = ({
  open,
  identity,
  inviteCode,
  networkStatus,
  onRefreshInvite,
  onClose,
  onCopy
}) => {
  const [copiedField, setCopiedField] = useState<'invite' | 'peer' | 'relay' | null>(null);
  const [refreshing, setRefreshing] = useState(false);

  if (!open) {
    return null;
  }

  const copyValue = async (
    field: 'invite' | 'peer' | 'relay',
    value: string | null | undefined
  ) => {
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

  const lastPublishedText = networkStatus?.lastDiscoveryPublishAt
    ? new Date(networkStatus.lastDiscoveryPublishAt).toLocaleTimeString()
    : 'Not published yet';

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal-card modal-card-wide" onClick={(e) => e.stopPropagation()}>
        <h3>Identity, Shareable Invite & Network Diagnostics</h3>

        <div className="field">
          <label>Shareable Invite Code (embeds Peer ID + active relay + display name)</label>
          <div className="hint-box mono" style={{ wordBreak: 'break-all' }}>
            {inviteCode ?? 'Not available'}
          </div>
          <div style={{ display: 'flex', gap: 8 }}>
            <button
              type="button"
              className="primary"
              disabled={!inviteCode}
              onClick={() => void copyValue('invite', inviteCode)}
            >
              {copiedField === 'invite' ? 'Copied Invite Code ✓' : 'Copy Invite Code'}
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
