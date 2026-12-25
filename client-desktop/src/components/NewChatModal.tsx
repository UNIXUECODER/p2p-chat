import React, { useEffect, useMemo, useState } from 'react';
import { avatarHue, avatarInitials, friendlyThreadTitle } from '../../shared/chatLogic';
import type { ContactDto, HandleResolveDto } from '../../shared/types';

interface NewChatModalProps {
  open: boolean;
  existingContacts: ContactDto[];
  ownPeerId: string | null;
  ownHandle: string | null;
  onClose: () => void;
  onResolveHandle: (handle: string) => Promise<HandleResolveDto>;
  onStartChat: (handleOrInput: string, refreshExisting: boolean) => Promise<void>;
}

const USERNAME_PATTERN = /^[a-z0-9][a-z0-9_]{2,31}$/;

function cleanHandle(raw: string): string {
  return raw.trim().replace(/^@+/, '').toLowerCase();
}

function avatarBg(seed: string): React.CSSProperties {
  const hue = avatarHue(seed);
  return {
    background: `linear-gradient(135deg, hsl(${hue}, 64%, 52%), hsl(${(hue + 28) % 360}, 66%, 40%))`
  };
}

export const NewChatModal: React.FC<NewChatModalProps> = ({
  open,
  existingContacts,
  ownPeerId,
  ownHandle,
  onClose,
  onResolveHandle,
  onStartChat
}) => {
  const [query, setQuery] = useState('');
  const [searching, setSearching] = useState(false);
  const [resolved, setResolved] = useState<HandleResolveDto | null>(null);
  const [lookupError, setLookupError] = useState<string | null>(null);
  const [starting, setStarting] = useState(false);

  useEffect(() => {
    if (open) {
      setQuery('');
      setSearching(false);
      setResolved(null);
      setLookupError(null);
      setStarting(false);
    }
  }, [open]);

  const bareUsername = useMemo(() => cleanHandle(query), [query]);
  const isValidSyntax = USERNAME_PATTERN.test(bareUsername);

  const normalizedOwnHandle = ownHandle ? cleanHandle(ownHandle) : null;
  const isOwnHandle = Boolean(
    (resolved?.found && resolved.peerId && ownPeerId && resolved.peerId === ownPeerId) ||
      (isValidSyntax && normalizedOwnHandle && bareUsername === normalizedOwnHandle)
  );

  useEffect(() => {
    if (!open || !bareUsername || !isValidSyntax || isOwnHandle) {
      setSearching(false);
      setResolved(null);
      setLookupError(null);
      return;
    }
    let cancelled = false;
    setSearching(true);
    setLookupError(null);

    const timer = setTimeout(() => {
      void onResolveHandle(bareUsername)
        .then((res) => {
          if (!cancelled) {
            setResolved(res);
          }
        })
        .catch(() => {
          if (!cancelled) {
            setResolved(null);
            setLookupError('Could not search right now. Check your connection and try again.');
          }
        })
        .finally(() => {
          if (!cancelled) {
            setSearching(false);
          }
        });
    }, 300);

    return () => {
      cancelled = true;
      clearTimeout(timer);
    };
  }, [open, bareUsername, isValidSyntax, isOwnHandle, onResolveHandle]);

  const existingMatch = useMemo(() => {
    if (!resolved?.found || !resolved.peerId) {
      return null;
    }
    return existingContacts.find((c) => c.peerId === resolved.peerId) ?? null;
  }, [resolved, existingContacts]);

  if (!open) {
    return null;
  }

  const handleStart = async () => {
    if (!resolved?.found || isOwnHandle) {
      return;
    }
    setStarting(true);
    setLookupError(null);
    try {
      await onStartChat(`@${bareUsername}`, Boolean(existingMatch));
      onClose();
    } catch (err) {
      setLookupError(err instanceof Error ? err.message : 'Could not start chat.');
    } finally {
      setStarting(false);
    }
  };

  const foundDisplayName = resolved?.found
    ? friendlyThreadTitle(existingMatch?.displayName ?? resolved.displayName, resolved.handle)
    : '';

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal-card" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header">
          <div>
            <h2>New Chat</h2>
            <p className="modal-subtitle">Find someone by their @username.</p>
          </div>
          <button type="button" className="icon-btn" aria-label="Close" onClick={onClose}>
            ✕
          </button>
        </div>

        <div className="field">
          <label htmlFor="new-chat-username">Username</label>
          <div className="input-prefix-wrap">
            <span className="input-prefix" aria-hidden="true">
              @
            </span>
            <input
              id="new-chat-username"
              value={query}
              disabled={starting}
              onChange={(e) => {
                setQuery(e.target.value);
                setLookupError(null);
              }}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && resolved?.found && !isOwnHandle && !starting) {
                  e.preventDefault();
                  void handleStart();
                } else if (e.key === 'Escape') {
                  onClose();
                }
              }}
              placeholder="username"
              autoFocus
            />
          </div>
        </div>

        {bareUsername.length > 0 && !isValidSyntax && (
          <div className="modal-status-line muted">
            Enter 3–32 lowercase letters, numbers, or underscores.
          </div>
        )}

        {isOwnHandle && (
          <div className="modal-status-line muted">
            That&apos;s your own username — share <strong>@{bareUsername}</strong> with a friend so
            they can message you!
          </div>
        )}

        {searching && <div className="modal-status-line muted">Searching for @{bareUsername}…</div>}

        {!searching && lookupError && (
          <div className="inline-alert error" role="alert">
            {lookupError}
          </div>
        )}

        {!searching && !lookupError && !isOwnHandle && resolved && !resolved.found && (
          <div className="empty-lookup-card">
            No one found with username <strong>{resolved.handle}</strong> yet.
          </div>
        )}

        {!searching && !isOwnHandle && resolved?.found && (
          <div className="found-user-card">
            <div className="avatar md" style={avatarBg(resolved.peerId ?? resolved.handle)}>
              {avatarInitials(foundDisplayName)}
            </div>
            <div className="found-user-meta">
              <div className="found-user-name">{foundDisplayName}</div>
              <div className="found-user-handle">{resolved.handle}</div>
            </div>
            <button
              type="button"
              className="btn-primary"
              disabled={starting}
              onClick={() => void handleStart()}
            >
              {starting ? 'Opening…' : existingMatch ? 'Open Chat' : 'Start Chat'}
            </button>
          </div>
        )}

        <div className="modal-footer">
          <button type="button" className="btn-ghost" onClick={onClose}>
            Cancel
          </button>
        </div>
      </div>
    </div>
  );
};
