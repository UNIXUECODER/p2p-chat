import React, { useState } from 'react';

interface CreateIdentityModalProps {
  open: boolean;
  onCreate: (displayName: string) => Promise<void>;
  onOpenConnectSettings: () => void;
}

export const CreateIdentityModal: React.FC<CreateIdentityModalProps> = ({
  open,
  onCreate,
  onOpenConnectSettings
}) => {
  const [displayName, setDisplayName] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  if (!open) {
    return null;
  }

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = displayName.trim();
    if (!trimmed) {
      setError('Choose a display name to initialize your local identity.');
      return;
    }
    if (Array.from(trimmed).length > 64) {
      setError('Display name must be 64 characters or fewer.');
      return;
    }
    setError(null);
    setSubmitting(true);
    try {
      await onCreate(trimmed);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="modal-backdrop">
      <form className="modal-card onboarding-card" onSubmit={handleSubmit}>
        <div className="onboarding-badge">Post-Quantum End-to-End Encrypted</div>
        <h3>Create Your Local Identity</h3>
        <p className="modal-lead">
          Your daemon is connected and ready for first-run setup. Creating an identity generates an{' '}
          <strong>Ed25519</strong> P2P network keypair and a <strong>Signal PQXDH (X25519 + Kyber-1024)</strong>{' '}
          session vault locally on this device—no phone number, email, or central account exists.
        </p>

        <div className="field">
          <label htmlFor="onboard-display-name">Display Name (shared in your invite code)</label>
          <input
            id="onboard-display-name"
            value={displayName}
            disabled={submitting}
            maxLength={64}
            onChange={(e) => {
              setDisplayName(e.target.value);
              if (error) {
                setError(null);
              }
            }}
            placeholder="e.g. Abhimanyu"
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
            {submitting ? 'Generating Keys & Starting Node…' : 'Generate Identity & Start'}
          </button>
        </div>
      </form>
    </div>
  );
};
