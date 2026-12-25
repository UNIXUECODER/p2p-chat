import React, { useState } from 'react';
import { avatarHue, avatarInitials } from '../../shared/chatLogic';

interface UnlockScreenProps {
  displayName: string | null;
  onUnlock: (passphrase: string) => Promise<void>;
}

function avatarBg(seed: string): React.CSSProperties {
  const hue = avatarHue(seed);
  return {
    background: `linear-gradient(135deg, hsl(${hue}, 64%, 52%), hsl(${(hue + 28) % 360}, 66%, 40%))`
  };
}

export const UnlockScreen: React.FC<UnlockScreenProps> = ({ displayName, onUnlock }) => {
  const [passphrase, setPassphrase] = useState('');
  const [showPassphrase, setShowPassphrase] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const label = displayName?.trim() || 'P2P';

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!passphrase) {
      setError('Enter your passphrase to continue.');
      return;
    }
    setError(null);
    setSubmitting(true);
    try {
      await onUnlock(passphrase);
    } catch (err) {
      setError(
        err instanceof Error && err.message.toLowerCase().includes('invalid')
          ? 'Incorrect passphrase. Please try again.'
          : err instanceof Error
            ? err.message
            : 'Could not unlock your chats.'
      );
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="auth-stage">
      <form className="auth-card auth-card-compact" onSubmit={handleSubmit}>
        <div className="avatar lg" style={avatarBg(label)}>
          {avatarInitials(label)}
        </div>

        <div className="auth-heading">
          <h1>{displayName ? `Welcome back, ${displayName}` : 'Welcome back'}</h1>
          <p>Enter your passphrase to unlock your chats.</p>
        </div>

        <div className="field">
          <label htmlFor="unlock-passphrase">Passphrase</label>
          <div className="input-suffix-wrap">
            <input
              id="unlock-passphrase"
              type={showPassphrase ? 'text' : 'password'}
              value={passphrase}
              disabled={submitting}
              onChange={(e) => {
                setPassphrase(e.target.value);
                if (error) {
                  setError(null);
                }
              }}
              placeholder="Enter your passphrase"
              autoFocus
            />
            <button
              type="button"
              className="input-inline-toggle"
              onClick={() => setShowPassphrase((v) => !v)}
              tabIndex={-1}
            >
              {showPassphrase ? 'Hide' : 'Show'}
            </button>
          </div>
        </div>

        {error && (
          <div className="inline-alert error" role="alert">
            {error}
          </div>
        )}

        <button type="submit" className="btn-primary btn-block btn-lg" disabled={submitting}>
          {submitting ? 'Unlocking…' : 'Unlock'}
        </button>
      </form>
    </div>
  );
};
