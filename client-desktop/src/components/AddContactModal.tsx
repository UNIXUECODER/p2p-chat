import React, { useEffect, useMemo, useState } from 'react';
import { parseContactInput, shortPeerId } from '../../shared/chatLogic';
import type { ContactDto, HandleResolveDto } from '../../shared/types';

interface AddContactModalProps {
  open: boolean;
  existingContacts: ContactDto[];
  ownPeerId: string | null;
  onClose: () => void;
  onResolveHandle: (handle: string, discoveryAddress?: string | null) => Promise<HandleResolveDto>;
  onAdd: (input: string, refreshExisting: boolean, discoveryOverride?: string | null) => Promise<void>;
}

export const AddContactModal: React.FC<AddContactModalProps> = ({
  open,
  existingContacts,
  ownPeerId,
  onClose,
  onResolveHandle,
  onAdd
}) => {
  const [inviteCode, setInviteCode] = useState('');
  const [manualDiscovery, setManualDiscovery] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [resolvingHandle, setResolvingHandle] = useState(false);
  const [resolvedHandle, setResolvedHandle] = useState<HandleResolveDto | null>(null);
  const [resolveError, setResolveError] = useState<string | null>(null);

  useEffect(() => {
    if (open) {
      setInviteCode('');
      setManualDiscovery('');
      setError(null);
      setSubmitting(false);
      setResolvingHandle(false);
      setResolvedHandle(null);
      setResolveError(null);
    }
  }, [open]);

  const parsed = useMemo(() => parseContactInput(inviteCode), [inviteCode]);

  const handleLookupTarget = parsed.kind === 'handle' ? parsed.bareHandle : null;
  const handleDiscoveryAddr =
    parsed.kind === 'handle' ? parsed.discoveryAddress || manualDiscovery.trim() || null : null;

  useEffect(() => {
    if (!open || !handleLookupTarget) {
      setResolvingHandle(false);
      setResolvedHandle(null);
      setResolveError(null);
      return;
    }
    let cancelled = false;
    setResolvingHandle(true);
    setResolveError(null);
    const timer = setTimeout(() => {
      void onResolveHandle(handleLookupTarget, handleDiscoveryAddr)
        .then((res) => {
          if (!cancelled) {
            setResolvedHandle(res);
          }
        })
        .catch((err) => {
          if (!cancelled) {
            setResolvedHandle(null);
            setResolveError(err instanceof Error ? err.message : String(err));
          }
        })
        .finally(() => {
          if (!cancelled) {
            setResolvingHandle(false);
          }
        });
    }, 350);

    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [open, handleLookupTarget, handleDiscoveryAddr, onResolveHandle]);

  const resolvedPeerId =
    parsed.kind === 'invite'
      ? parsed.preview.peerId
      : resolvedHandle?.found
        ? resolvedHandle.peerId ?? null
        : null;

  const existingMatch = useMemo(
    () => (resolvedPeerId ? existingContacts.find((c) => c.peerId === resolvedPeerId) ?? null : null),
    [resolvedPeerId, existingContacts]
  );
  const isSelf = Boolean(resolvedPeerId && ownPeerId && resolvedPeerId === ownPeerId);

  if (!open) {
    return null;
  }

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = inviteCode.trim();
    if (!trimmed) {
      setError('Paste an invite code, deep link, or @handle first.');
      return;
    }
    if (parsed.kind === 'invalid-handle') {
      setError(parsed.message);
      return;
    }
    if (isSelf) {
      setError('This is your own identity — share it with a contact instead.');
      return;
    }
    setError(null);
    setSubmitting(true);
    try {
      const override = parsed.kind === 'handle' && !parsed.discoveryAddress ? manualDiscovery.trim() || null : null;
      await onAdd(trimmed, Boolean(existingMatch), override);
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
        <h3>{existingMatch ? 'Refresh Existing Contact Route' : 'Add Contact via @handle or Invite'}</h3>
        <div className="field">
          <label htmlFor="invite-input">@handle, p2pchat:// link, or Invite Code</label>
          <textarea
            id="invite-input"
            rows={3}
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
            placeholder="@alice, @alice@/ip4/.../p2p/..., p2pchat://u/alice, or base64url invite code"
            autoFocus
          />
        </div>

        {parsed.kind === 'handle' && !parsed.discoveryAddress && (
          <div className="field">
            <label htmlFor="handle-discovery-override">
              Relay / Discovery Multiaddr (optional, if contact is on a different relay)
            </label>
            <input
              id="handle-discovery-override"
              value={manualDiscovery}
              disabled={submitting}
              onChange={(e) => setManualDiscovery(e.target.value)}
              placeholder="Leave blank to query your active relay"
            />
          </div>
        )}

        {parsed.kind === 'invalid-handle' && (
          <div className="error-text">{parsed.message}</div>
        )}

        {parsed.kind === 'handle' && resolvingHandle && (
          <div className="resolving-text">Looking up {parsed.handle} & verifying signed record…</div>
        )}

        {parsed.kind === 'handle' && !resolvingHandle && resolveError && (
          <div className="error-text">{resolveError}</div>
        )}

        {parsed.kind === 'handle' && !resolvingHandle && resolvedHandle && !resolvedHandle.found && (
          <div className="hint-box">
            No peer currently owns <strong>{resolvedHandle.handle}</strong> on that discovery server.
          </div>
        )}

        {parsed.kind === 'invite' && (
          <div className="invite-preview-card">
            <div className="preview-row">
              <span className="meta-label">Name</span>
              <span>{parsed.preview.displayName || 'Anonymous Peer'}</span>
            </div>
            <div className="preview-row">
              <span className="meta-label">Peer ID</span>
              <span className="mono">{shortPeerId(parsed.preview.peerId)}</span>
            </div>
            <div className="preview-row">
              <span className="meta-label">Relay / Discovery</span>
              <span className="mono" style={{ wordBreak: 'break-all' }}>
                {parsed.preview.discoveryAddress || 'Uses your configured default relay'}
              </span>
            </div>
            {existingMatch && (
              <div className="preview-note">
                Already in your contacts — submitting will verify & refresh their latest discovery record and relay route.
              </div>
            )}
          </div>
        )}

        {parsed.kind === 'handle' && resolvedHandle?.found && resolvedHandle.peerId && (
          <div className="invite-preview-card">
            <div className="preview-row">
              <span className="meta-label">Handle</span>
              <span className="handle-chip">{resolvedHandle.handle}</span>
            </div>
            <div className="preview-row">
              <span className="meta-label">Name</span>
              <span>{resolvedHandle.displayName || 'Anonymous Peer'}</span>
            </div>
            <div className="preview-row">
              <span className="meta-label">Peer ID</span>
              <span className="mono">{shortPeerId(resolvedHandle.peerId)}</span>
            </div>
            <div className="preview-row">
              <span className="meta-label">Relay / Discovery</span>
              <span className="mono" style={{ wordBreak: 'break-all' }}>
                {resolvedHandle.relayMultiaddr || handleDiscoveryAddr || 'Uses your configured default relay'}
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
          <button
            type="submit"
            className="primary"
            disabled={submitting || isSelf || parsed.kind === 'invalid-handle'}
          >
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
