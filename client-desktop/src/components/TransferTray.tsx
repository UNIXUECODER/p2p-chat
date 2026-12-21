import React from 'react';
import { describeFailureReason, formatBytes, shortPeerId } from '../../shared/chatLogic';
import type { FileOfferDto, OutgoingTransferDto, TransferState } from '../../shared/types';

interface TransferTrayProps {
  incoming: FileOfferDto[];
  outgoing: OutgoingTransferDto[];
  onAccept: (offer: FileOfferDto) => Promise<void>;
  onCancel: (transferId: string) => Promise<void>;
  onDismiss: (transferId: string) => void;
  onOpenFile: (filePath: string) => Promise<void>;
  onShowInFolder: (filePath: string) => Promise<void>;
}

function renderProgress(chunks: number, total: number, state: TransferState): number {
  if (state === 'COMPLETED') {
    return 100;
  }
  return total > 0 ? Math.min(100, Math.round((chunks / total) * 100)) : 0;
}

function isTerminal(state: TransferState): boolean {
  return state === 'COMPLETED' || state === 'FAILED' || state === 'CANCELLED';
}

export const TransferTray: React.FC<TransferTrayProps> = ({
  incoming,
  outgoing,
  onAccept,
  onCancel,
  onDismiss,
  onOpenFile,
  onShowInFolder
}) => {
  if (incoming.length === 0 && outgoing.length === 0) {
    return null;
  }

  return (
    <div className="transfers-tray">
      {incoming.map((offer) => {
        const pct = renderProgress(offer.chunksReceived, offer.totalChunks, offer.state);
        const canAccept = offer.state === 'OFFERED';
        const done = isTerminal(offer.state);

        return (
          <div key={offer.transferId} className="transfer-card">
            <div className="transfer-info">
              <div className="transfer-header-row">
                <div className="transfer-name" title={offer.fileName}>
                  ↓ {offer.fileName} <span className="transfer-size">({formatBytes(offer.fileSize)})</span>
                </div>
                <span className={`transfer-badge ${offer.state}`}>{offer.state}</span>
              </div>
              <div className="transfer-sub">
                From {shortPeerId(offer.senderPeerId)}
                {offer.totalChunks > 0
                  ? ` • ${offer.chunksReceived}/${offer.totalChunks} chunks (${pct}%)`
                  : ''}
                {offer.savePath && offer.state === 'COMPLETED' ? ` • Saved to ${offer.savePath}` : ''}
              </div>
              {(offer.state === 'IN_PROGRESS' || offer.state === 'ACCEPTED') && (
                <div className="progress-bar">
                  <div className="progress-fill" style={{ width: `${pct}%` }} />
                </div>
              )}
            </div>
            <div className="transfer-actions">
              {canAccept && (
                <>
                  <button type="button" className="primary" onClick={() => void onAccept(offer)}>
                    Accept & Save…
                  </button>
                  <button
                    type="button"
                    className="btn-danger-ghost"
                    onClick={() => void onCancel(offer.transferId)}
                  >
                    Decline
                  </button>
                </>
              )}
              {!canAccept && !done && (
                <button
                  type="button"
                  className="btn-danger-ghost"
                  onClick={() => void onCancel(offer.transferId)}
                >
                  Cancel
                </button>
              )}
              {done && (
                <>
                  {offer.state === 'COMPLETED' && offer.savePath && (
                    <>
                      <button
                        type="button"
                        className="btn-compact"
                        onClick={() => void onOpenFile(offer.savePath!)}
                      >
                        Open
                      </button>
                      <button
                        type="button"
                        className="btn-compact"
                        onClick={() => void onShowInFolder(offer.savePath!)}
                      >
                        Folder
                      </button>
                    </>
                  )}
                  <button type="button" onClick={() => onDismiss(offer.transferId)}>
                    Dismiss
                  </button>
                </>
              )}
            </div>
          </div>
        );
      })}

      {outgoing.map((tx) => {
        const pct = renderProgress(tx.chunksReceived, tx.totalChunks, tx.state);
        const done = isTerminal(tx.state);

        return (
          <div key={tx.transferId} className="transfer-card">
            <div className="transfer-info">
              <div className="transfer-header-row">
                <div className="transfer-name" title={tx.filePath}>
                  ↑ {tx.fileName}
                  {tx.fileSize !== undefined ? (
                    <span className="transfer-size"> ({formatBytes(tx.fileSize)})</span>
                  ) : null}
                </div>
                <span className={`transfer-badge ${tx.failureReason ? 'FAILED' : tx.state}`}>
                  {tx.failureReason ? 'OFFER UNDELIVERED' : tx.state}
                </span>
              </div>
              <div className="transfer-sub">
                {tx.failureReason
                  ? describeFailureReason(tx.failureReason)
                  : tx.state === 'OFFERED'
                    ? 'Encrypted offer sent — waiting for peer to accept…'
                    : tx.totalChunks > 0
                      ? `${tx.chunksReceived}/${tx.totalChunks} chunks encrypted & sent (${pct}%)`
                      : tx.state}
              </div>
              {tx.state === 'IN_PROGRESS' && (
                <div className="progress-bar">
                  <div className="progress-fill" style={{ width: `${pct}%` }} />
                </div>
              )}
            </div>
            <div className="transfer-actions">
              {tx.filePath && (
                <button
                  type="button"
                  className="btn-compact"
                  onClick={() => void onShowInFolder(tx.filePath)}
                >
                  Folder
                </button>
              )}
              {!done && (
                <button
                  type="button"
                  className="btn-danger-ghost"
                  onClick={() => void onCancel(tx.transferId)}
                >
                  Cancel
                </button>
              )}
              {done && (
                <button type="button" onClick={() => onDismiss(tx.transferId)}>
                  Dismiss
                </button>
              )}
            </div>
          </div>
        );
      })}
    </div>
  );
};
