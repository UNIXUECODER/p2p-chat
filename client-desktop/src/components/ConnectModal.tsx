import React, { useEffect, useState } from 'react';
import type { ConnectionStatus, DaemonConnectionProfile } from '../../shared/types';

interface ConnectModalProps {
  open: boolean;
  status: ConnectionStatus;
  onClose: () => void;
  onConnect: (profile: Partial<DaemonConnectionProfile>) => Promise<void>;
}

export const ConnectModal: React.FC<ConnectModalProps> = ({ open, status, onClose, onConnect }) => {
  const [host, setHost] = useState(status.profile.host);
  const [rpcPort, setRpcPort] = useState(String(status.profile.rpcPort));
  const [dataDir, setDataDir] = useState(status.profile.dataDir);
  const [token, setToken] = useState(status.profile.token ?? '');
  const [submitting, setSubmitting] = useState(false);
  const [localError, setLocalError] = useState<string | null>(null);

  useEffect(() => {
    if (open) {
      setHost(status.profile.host);
      setRpcPort(String(status.profile.rpcPort));
      setDataDir(status.profile.dataDir);
      setToken(status.profile.token ?? '');
      setLocalError(null);
    }
  }, [open, status.profile]);

  if (!open) {
    return null;
  }

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    const parsedPort = Number.parseInt(rpcPort.trim(), 10);
    if (!Number.isInteger(parsedPort) || parsedPort < 1 || parsedPort > 65535) {
      setLocalError('RPC port must be between 1 and 65535.');
      return;
    }
    if (!dataDir.trim() && !token.trim()) {
      setLocalError('Provide a data directory (to read rpc-token) or an explicit token.');
      return;
    }
    setLocalError(null);
    setSubmitting(true);
    try {
      await onConnect({
        host: host.trim() || '127.0.0.1',
        rpcPort: parsedPort,
        dataDir: dataDir.trim(),
        token: token.trim() || undefined,
        tokenFile: undefined
      });
      onClose();
    } catch (err) {
      setLocalError(err instanceof Error ? err.message : String(err));
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <form className="modal-card" onClick={(e) => e.stopPropagation()} onSubmit={handleSubmit}>
        <h3>Connect to node-daemon</h3>
        <div className="field">
          <label htmlFor="conn-host">Host</label>
          <input
            id="conn-host"
            value={host}
            onChange={(e) => setHost(e.target.value)}
            placeholder="127.0.0.1"
          />
        </div>
        <div className="field">
          <label htmlFor="conn-port">JSON-RPC Port</label>
          <input
            id="conn-port"
            type="number"
            min={1}
            max={65535}
            value={rpcPort}
            onChange={(e) => setRpcPort(e.target.value)}
            placeholder="9400"
          />
        </div>
        <div className="field">
          <label htmlFor="conn-datadir">Daemon Data Directory (reads rpc-token automatically)</label>
          <input
            id="conn-datadir"
            value={dataDir}
            onChange={(e) => setDataDir(e.target.value)}
            placeholder="C:/p2p/a"
          />
        </div>
        <div className="field">
          <label htmlFor="conn-token">Explicit Token Override (optional)</label>
          <input
            id="conn-token"
            value={token}
            onChange={(e) => setToken(e.target.value)}
            placeholder="Leave blank to read <dataDir>/rpc-token"
          />
        </div>

        {(localError || status.error) && (
          <div className="error-text">{localError ?? status.error}</div>
        )}

        <div className="hint-box mono">
          ./gradlew :node-daemon:runDaemon -Pdaemonargs="--rpc-port {rpcPort || '9400'} --data-dir {dataDir || '~/.p2p-chat'}"
        </div>

        <div className="modal-actions">
          <button type="button" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" className="primary" disabled={submitting}>
            {submitting ? 'Connecting...' : 'Connect'}
          </button>
        </div>
      </form>
    </div>
  );
};
