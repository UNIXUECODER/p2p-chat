import React, { useEffect, useState } from 'react';

interface OnboardingScreenProps {
  mode: 'create' | 'claim-handle';
  existingDisplayName?: string | null;
  initialUsername?: string;
  initialError?: string | null;
  onCreateAccount: (displayName: string, username: string, passphrase: string) => Promise<void>;
  onClaimHandleOnly: (username: string) => Promise<void>;
  onSkipHandle?: () => void;
}

const USERNAME_PATTERN = /^[a-z0-9][a-z0-9_]{2,31}$/;
const MIN_PASSPHRASE_LEN = 8;

function sanitizeUsernameInput(raw: string): string {
  return raw.replace(/^@+/, '').toLowerCase().replace(/[^a-z0-9_]/g, '').slice(0, 32);
}

export const OnboardingScreen: React.FC<OnboardingScreenProps> = ({
  mode,
  existingDisplayName,
  initialUsername = '',
  initialError = null,
  onCreateAccount,
  onClaimHandleOnly,
  onSkipHandle
}) => {
  const [displayName, setDisplayName] = useState(existingDisplayName ?? '');
  const [username, setUsername] = useState(sanitizeUsernameInput(initialUsername));
  const [passphrase, setPassphrase] = useState('');
  const [confirmPassphrase, setConfirmPassphrase] = useState('');
  const [showPassphrase, setShowPassphrase] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(initialError);

  useEffect(() => {
    setError(initialError);
  }, [initialError]);

  useEffect(() => {
    if (initialUsername) {
      setUsername(sanitizeUsernameInput(initialUsername));
    }
  }, [initialUsername]);

  const isClaimOnly = mode === 'claim-handle';

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);

    const cleanUsername = sanitizeUsernameInput(username);
    if (!USERNAME_PATTERN.test(cleanUsername)) {
      setError('Username must be 3–32 letters, numbers, or underscores.');
      return;
    }

    if (isClaimOnly) {
      setSubmitting(true);
      try {
        await onClaimHandleOnly(cleanUsername);
      } catch (err) {
        setError(err instanceof Error ? err.message : String(err));
      } finally {
        setSubmitting(false);
      }
      return;
    }

    const cleanName = displayName.trim();
    if (!cleanName) {
      setError('Enter your display name to continue.');
      return;
    }
    if (Array.from(cleanName).length > 64) {
      setError('Display name must be 64 characters or fewer.');
      return;
    }
    if (passphrase.length < MIN_PASSPHRASE_LEN) {
      setError(`Choose a passphrase of at least ${MIN_PASSPHRASE_LEN} characters.`);
      return;
    }
    if (passphrase !== confirmPassphrase) {
      setError('Passphrases do not match.');
      return;
    }

    setSubmitting(true);
    try {
      await onCreateAccount(cleanName, cleanUsername, passphrase);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="auth-stage">
      <form className="auth-card" onSubmit={handleSubmit}>
        <div className="brand-mark" aria-hidden="true">
          <svg width="26" height="26" viewBox="0 0 24 24" fill="none">
            <path
              d="M12 3L4.5 6.3V11.8C4.5 16.4 7.7 20.6 12 21.8C16.3 20.6 19.5 16.4 19.5 11.8V6.3L12 3Z"
              stroke="currentColor"
              strokeWidth="1.8"
              strokeLinejoin="round"
            />
            <path
              d="M8.8 12.1L11 14.3L15.4 9.9"
              stroke="currentColor"
              strokeWidth="1.9"
              strokeLinecap="round"
              strokeLinejoin="round"
            />
          </svg>
        </div>

        <div className="auth-heading">
          <h1>{isClaimOnly ? 'Pick your @username' : 'Create your account'}</h1>
          <p>
            {isClaimOnly
              ? 'Choose a unique username so friends can find and message you right away.'
              : 'Private, end-to-end encrypted messaging across any network. No phone number or email required.'}
          </p>
        </div>

        {!isClaimOnly && (
          <div className="field">
            <label htmlFor="setup-display-name">Display Name</label>
            <input
              id="setup-display-name"
              value={displayName}
              disabled={submitting}
              maxLength={64}
              onChange={(e) => {
                setDisplayName(e.target.value);
                if (error) {
                  setError(null);
                }
              }}
              placeholder="e.g. Alex Rivera"
              autoFocus
            />
          </div>
        )}

        <div className="field">
          <label htmlFor="setup-username">Username</label>
          <div className="input-prefix-wrap">
            <span className="input-prefix" aria-hidden="true">
              @
            </span>
            <input
              id="setup-username"
              value={username}
              disabled={submitting}
              maxLength={32}
              onChange={(e) => {
                setUsername(sanitizeUsernameInput(e.target.value));
                if (error) {
                  setError(null);
                }
              }}
              placeholder="your_username"
              autoFocus={isClaimOnly}
            />
          </div>
          <span className="field-hint">3–32 lowercase letters, numbers, or underscores</span>
        </div>

        {!isClaimOnly && (
          <>
            <div className="field">
              <label htmlFor="setup-passphrase">Vault Passphrase</label>
              <div className="input-suffix-wrap">
                <input
                  id="setup-passphrase"
                  type={showPassphrase ? 'text' : 'password'}
                  value={passphrase}
                  disabled={submitting}
                  onChange={(e) => {
                    setPassphrase(e.target.value);
                    if (error) {
                      setError(null);
                    }
                  }}
                  placeholder="At least 8 characters"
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

            <div className="field">
              <label htmlFor="setup-passphrase-confirm">Confirm Passphrase</label>
              <input
                id="setup-passphrase-confirm"
                type={showPassphrase ? 'text' : 'password'}
                value={confirmPassphrase}
                disabled={submitting}
                onChange={(e) => {
                  setConfirmPassphrase(e.target.value);
                  if (error) {
                    setError(null);
                  }
                }}
                placeholder="Re-enter your passphrase"
              />
            </div>
          </>
        )}

        {error && (
          <div className="inline-alert error" role="alert">
            {error}
          </div>
        )}

        <button type="submit" className="btn-primary btn-block btn-lg" disabled={submitting}>
          {submitting
            ? isClaimOnly
              ? 'Reserving username…'
              : 'Setting up your encrypted vault…'
            : isClaimOnly
              ? 'Save Username'
              : 'Get Started'}
        </button>

        {isClaimOnly && onSkipHandle && (
          <button
            type="button"
            className="btn-link"
            disabled={submitting}
            onClick={onSkipHandle}
          >
            Skip for now
          </button>
        )}
      </form>
    </div>
  );
};
