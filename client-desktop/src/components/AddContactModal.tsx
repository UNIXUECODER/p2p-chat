import React, { useEffect, useState } from 'react';

interface AddContactModalProps {
  open: boolean;
  onClose: () => void;
  onAdd: (inviteCode: string) => Promise<void>;
}

export const AddContactModal: React.FC<AddContactModalProps> = ({ open, onClose, onAdd }) => {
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
    setError(null);
    setSubmitting(true);
    try {
      await onAdd(trimmed);
      onClose();
    } catch (err) {
      const msg = err instanceof Error && err.message.trim()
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
        <h3>Add Contact</h3>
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
            placeholder="Paste base64url invite code from peer..."
            autoFocus
          />
        </div>
        {submitting && (
          <div className="resolving-text">Resolving invite code via relay discovery...</div>
        )}
        {error && <div className="error-text" role="alert">{error}</div>}
        <div className="modal-actions">
          <button type="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="primary" disabled={submitting}>
            {submitting ? 'Resolving...' : 'Add Contact'}
          </button>
        </div>
      </form>
    </div>
  );
};
