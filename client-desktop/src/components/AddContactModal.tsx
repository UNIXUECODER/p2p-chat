import React, { useEffect, useMemo, useState } from 'react';
import { decodeInvitePayload, shortPeerId } from '../../shared/chatLogic';
import type { ContactDto } from '../../shared/types';

interface AddContactModalProps {
  open: boolean;
  existingContacts: ContactDto[];
  ownPeerId: string | null;
  onClose: () => void;
  onAdd: (inviteCode: string, refreshExisting: boolean) => Promise<void>;
}

export const AddContactModal: React.FC<AddContactModalProps> = ({
  open,
  existingContacts,
  ownPeerId,
  onClose,
  onAdd
}) => {
  const [inviteCode, setInviteCode] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (open) {
      setInviteCode('');
      setError(null);
      setSubmitting(false);
    }
  }, [open]);

  const preview = useMemo(() => decodeInvitePayload(inviteCode), [inviteCode]);
  const existingMatch = useMemo(
    () => (preview ? existingContacts.find((c) => c.peerId === preview.peerId) ?? null : null),
    [preview, existingContacts]
  );
  const isSelf = Boolean(preview && ownPeerId && preview.peerId === ownPeerId);

  if (!open) {
    return null;
  }

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = inviteCode.trim();
    if (!trimmed) {
      setError('Paste an invite code first.');
      return;
    }
    if (isSelf) {
      setError('This is your own invite code — share it with a contact instead.');
      return;
    }
    setError(null);
    setSubmitting(true);
    try {
      await onAdd(trimmed, Boolean(existingMatch));
      onClose();
    } catch (err) {
      const msg =
        err instanceof Error && err.message.trim()
          ? err.message
          : String(err || 'Failed to add contact');
      setError(msg);
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <form className="modal-card" onClick={(e) => e.stopPropagation()} onSubmit={handleSubmit}>
        <h3>{existingMatch ? 'Refresh Existing Contact Route' : 'Add Contact via Invite'}</h3>
        <div className="field">
          <label htmlFor="invite-input">Invite Code</label>
          <textarea
            id="invite-input"
            rows={4}
            value={inviteCode}
            disabled={submitting}
            onChange={(e) => {
              setInviteCode(e.target.value);
              if (error) {
                setError(null);
              }
            }}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                e.currentTarget.form?.requestSubmit();
              }
            }}
            placeholder="Paste base64url invite code from peer…"
            autoFocus
          />
        </div>

        {preview && (
          <div className="invite-preview-card">
            <div className="preview-row">
              <span className="meta-label">Name</span>
              <span>{preview.displayName || 'Anonymous Peer'}</span>
            </div>
            <div className="preview-row">
              <span className="meta-label">Peer ID</span>
              <span className="mono">{shortPeerId(preview.peerId)}</span>
            </div>
            <div className="preview-row">
              <span className="meta-label">Relay / Discovery</span>
              <span className="mono" style={{ wordBreak: 'break-all' }}>
                {preview.discoveryAddress || 'Uses your configured default relay'}
              </span>
            </div>
            {existingMatch && (
              <div className="preview-note">
                Already in your contacts — submitting will verify & refresh their latest discovery record and relay route.
              </div>
            )}
          </div>
        )}

        {submitting && (
          <div className="resolving-text">
            Querying discovery server & verifying Ed25519 signature…
          </div>
        )}
        {error && (
          <div className="error-text" role="alert">
            {error}
          </div>
        )}
        <div className="modal-actions">
          <button type="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="primary" disabled={submitting || isSelf}>
            {submitting
              ? 'Verifying…'
              : existingMatch
                ? 'Refresh Contact Route'
                : 'Verify & Add Contact'}
          </button>
        </div>
      </form>
    </div>
  );
};
