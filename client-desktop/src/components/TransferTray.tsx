import React from 'react';
import { formatBytes, shortPeerId } from '../../shared/chatLogic';
import type { FileOfferDto, OutgoingTransferDto, TransferState } from '../../shared/types';

interface TransferTrayProps {
  incoming: FileOfferDto[];
  outgoing: OutgoingTransferDto[];
  onAccept: (offer: FileOfferDto) => Promise<void>;
  onDismiss: (transferId: string) => void;
}

function renderProgress(chunks: number, total: number, state: TransferState): number {
  if (state === 'COMPLETED') {
    return 100;
  }
  return total > 0 ? Math.min(100, Math.round((chunks / total) * 100)) : 0;
}

export const TransferTray: React.FC<TransferTrayProps> = ({
  incoming,
  outgoing,
  onAccept,
  onDismiss
}) => {
  if (incoming.length === 0 && outgoing.length === 0) {
    return null;
  }

  return (
    <div className="transfers-tray">
      {incoming.map((offer) => {
        const pct = renderProgress(offer.chunksReceived, offer.totalChunks, offer.state);
        const canAccept = offer.state === 'OFFERED';
        const isDone = offer.state === 'COMPLETED' || offer.state === 'FAILED' || offer.state === 'CANCELLED';

        return (
          <div key={offer.transferId} className="transfer-card">
            <div className="transfer-info">
              <div className="transfer-header-row">
                <div className="transfer-name">
                  Incoming: {offer.fileName} ({formatBytes(offer.fileSize)})
                </div>
                <span className={`transfer-badge ${offer.state}`}>{offer.state}</span>
              </div>
              <div className="transfer-sub">
                From {shortPeerId(offer.senderPeerId)}
                {offer.totalChunks > 0 ? ` • ${offer.chunksReceived}/${offer.totalChunks} chunks` : ''}
              </div>
              {offer.state === 'IN_PROGRESS' && (
                <div className="progress-bar">
                  <div className="progress-fill" style={{ width: `${pct}%` }} />
                </div>
              )}
            </div>
            {canAccept && (
              <button type="button" className="primary" onClick={() => void onAccept(offer)}>
                Accept & Save...
              </button>
            )}
            {isDone && (
              <button type="button" onClick={() => onDismiss(offer.transferId)}>
                Dismiss
              </button>
            )}
          </div>
        );
      })}

      {outgoing.map((tx) => {
        const pct = renderProgress(tx.chunksReceived, tx.totalChunks, tx.state);
        const canDismiss = tx.state === 'OFFERED' || tx.state === 'COMPLETED' || tx.state === 'FAILED' || tx.state === 'CANCELLED';

        return (
          <div key={tx.transferId} className="transfer-card">
            <div className="transfer-info">
              <div className="transfer-header-row">
                <div className="transfer-name">Sending: {tx.fileName}</div>
                <span className={`transfer-badge ${tx.state}`}>{tx.state}</span>
              </div>
              <div className="transfer-sub">
                {tx.state === 'OFFERED'
                  ? 'Waiting for peer to accept...'
                  : tx.totalChunks > 0
                    ? `${tx.chunksReceived}/${tx.totalChunks} chunks sent`
                    : tx.state}
              </div>
              {tx.state === 'IN_PROGRESS' && (
                <div className="progress-bar">
                  <div className="progress-fill" style={{ width: `${pct}%` }} />
                </div>
              )}
            </div>
            {canDismiss && (
              <button type="button" onClick={() => onDismiss(tx.transferId)}>
                Dismiss
              </button>
            )}
          </div>
        );
      })}
    </div>
  );
};
