import React, { useState } from 'react';
import type { IdentityDto, NetworkStatusDto } from '../../shared/types';

interface InviteModalProps {
  open: boolean;
  identity: IdentityDto | null;
  inviteCode: string | null;
  networkStatus: NetworkStatusDto | null;
  onClose: () => void;
  onCopy: (text: string) => Promise<void>;
}

export const InviteModal: React.FC<InviteModalProps> = ({
  open,
  identity,
  inviteCode,
  networkStatus,
  onClose,
  onCopy
}) => {
  const [copiedField, setCopiedField] = useState<'invite' | 'peer' | null>(null);

  if (!open) {
    return null;
  }

  const copyValue = async (field: 'invite' | 'peer', value: string | null | undefined) => {
    if (!value) {
      return;
    }
    await onCopy(value);
    setCopiedField(field);
    setTimeout(() => setCopiedField(null), 1500);
  };

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal-card" onClick={(e) => e.stopPropagation()}>
        <h3>Identity & Shareable Invite</h3>
        <div className="field">
          <label>Peer ID</label>
          <div className="hint-box mono">{identity?.peerId ?? 'Unavailable'}</div>
          <div>
            <button type="button" onClick={() => void copyValue('peer', identity?.peerId)}>
              {copiedField === 'peer' ? 'Copied Peer ID' : 'Copy Peer ID'}
            </button>
          </div>
        </div>
        <div className="field">
          <label>Invite Code</label>
          <div className="hint-box mono">{inviteCode ?? 'Not available'}</div>
          <div>
            <button
              type="button"
              className="primary"
              disabled={!inviteCode}
              onClick={() => void copyValue('invite', inviteCode)}
            >
              {copiedField === 'invite' ? 'Copied Invite Code' : 'Copy Invite Code'}
            </button>
          </div>
        </div>
        <div className="field">
          <label>Listen Addresses</label>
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
