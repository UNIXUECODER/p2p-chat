import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  applyDeliveryStateUpdate,
  decodeInvitePayload,
  directConversationId,
  mergeChatThreads,
  shortPeerId,
  upsertOrderedMessage
} from '../shared/chatLogic';
import type {
  ConnectionStatus,
  ContactDto,
  ConversationDto,
  DaemonConnectionProfile,
  FileOfferDto,
  IdentityDto,
  MessageDto,
  NetworkStatusDto,
  OutgoingTransferDto
} from '../shared/types';
import { AddContactModal } from './components/AddContactModal';
import { ConnectModal } from './components/ConnectModal';
import { InviteModal } from './components/InviteModal';
import { TransferTray } from './components/TransferTray';

const HISTORY_PAGE_SIZE = 50;
const MAX_HISTORY_PAGES = 40;

function formatTimestamp(hlcTimestamp: string): string {
  if (!hlcTimestamp || hlcTimestamp.length < 19) {
    return '';
  }
  const ms = Number.parseInt(hlcTimestamp.slice(0, 19), 10);
  if (!Number.isFinite(ms)) {
    return '';
  }
  return new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
}

export default function App() {
  const [connStatus, setConnStatus] = useState<ConnectionStatus>({
    phase: 'connecting',
    profile: { host: '127.0.0.1', rpcPort: 9400, dataDir: '' },
    error: null
  });
  const [identity, setIdentity] = useState<IdentityDto | null>(null);
  const [inviteCode, setInviteCode] = useState<string | null>(null);
  const [networkStatus, setNetworkStatus] = useState<NetworkStatusDto | null>(null);
  const [contacts, setContacts] = useState<ContactDto[]>([]);
  const [conversations, setConversations] = useState<ConversationDto[]>([]);
  const [selectedConversationId, setSelectedConversationId] = useState<string | null>(null);
  const [messagesByConv, setMessagesByConv] = useState<Record<string, MessageDto[]>>({});
  const [unreadCounts, setUnreadCounts] = useState<Record<string, number>>({});
  const [incomingOffers, setIncomingOffers] = useState<FileOfferDto[]>([]);
  const [outgoingTransfers, setOutgoingTransfers] = useState<OutgoingTransferDto[]>([]);
  const [composerText, setComposerText] = useState('');
  const [sendingMessage, setSendingMessage] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionNotice, setActionNotice] = useState<string | null>(null);

  const [showConnectModal, setShowConnectModal] = useState(false);
  const [showAddContactModal, setShowAddContactModal] = useState(false);
  const [showInviteModal, setShowInviteModal] = useState(false);

  const selectedConvRef = useRef<string | null>(null);
  selectedConvRef.current = selectedConversationId;
  const ownPeerIdRef = useRef<string | null>(null);
  ownPeerIdRef.current = identity?.peerId ?? null;
  const messagesEndRef = useRef<HTMLDivElement | null>(null);

  const threads = useMemo(
    () => mergeChatThreads(identity?.peerId ?? null, conversations, contacts),
    [identity?.peerId, conversations, contacts]
  );

  const activeThread = useMemo(
    () => threads.find((t) => t.conversationId === selectedConversationId) ?? null,
    [threads, selectedConversationId]
  );

  const activeMessages = useMemo(
    () => (selectedConversationId ? messagesByConv[selectedConversationId] ?? [] : []),
    [messagesByConv, selectedConversationId]
  );

  const refreshSidebar = useCallback(async () => {
    const [contactList, conversationList] = await Promise.all([
      window.p2pBridge.callRpc<ContactDto[]>('contacts.list'),
      window.p2pBridge.callRpc<ConversationDto[]>('conversations.list')
    ]);
    setContacts(contactList);
    setConversations(conversationList);
  }, []);

  const refreshNetworkStatus = useCallback(async () => {
    try {
      const netStatus = await window.p2pBridge.callRpc<NetworkStatusDto>('network.status');
      setNetworkStatus(netStatus);
    } catch {
      // Best-effort sync alongside push events
    }
  }, []);

  const loadConversationHistory = useCallback(async (conversationId: string) => {
    const all: MessageDto[] = [];
    let cursor: string | null = null;
    for (let page = 0; page < MAX_HISTORY_PAGES; page++) {
      const params: Record<string, unknown> = {
        conversationId,
        limit: HISTORY_PAGE_SIZE
      };
      if (cursor) {
        params.cursor = cursor;
      }
      const batch = await window.p2pBridge.callRpc<MessageDto[]>('messages.history', params);
      if (batch.length === 0) {
        break;
      }
      all.push(...batch);
      if (batch.length < HISTORY_PAGE_SIZE) {
        break;
      }
      cursor = batch[batch.length - 1].hlcTimestamp;
    }

    setMessagesByConv((prev) => {
      let merged = prev[conversationId] ?? [];
      for (const msg of all) {
        merged = upsertOrderedMessage(merged, msg);
      }
      return { ...prev, [conversationId]: merged };
    });
  }, []);

  const bootstrapConnectedDaemon = useCallback(async () => {
    setActionError(null);
    try {
      const [id, invite, netStatus] = await Promise.all([
        window.p2pBridge.callRpc<IdentityDto>('identity.get'),
        window.p2pBridge.callRpc<{ inviteCode: string }>('identity.inviteCode'),
        window.p2pBridge.callRpc<NetworkStatusDto>('network.status')
      ]);
      setIdentity(id);
      setInviteCode(invite.inviteCode);
      setNetworkStatus(netStatus);
      await refreshSidebar();
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    }
  }, [refreshSidebar]);

  useEffect(() => {
    void window.p2pBridge.getConnectionStatus().then((initial) => {
      setConnStatus(initial);
      if (initial.phase === 'connected') {
        void bootstrapConnectedDaemon();
      }
    });

    const unsubStatus = window.p2pBridge.onConnectionStatus((status) => {
      setConnStatus(status);
      if (status.phase === 'connected') {
        setSelectedConversationId(null);
        setMessagesByConv({});
        setUnreadCounts({});
        void bootstrapConnectedDaemon();
      } else if (status.phase === 'disconnected') {
        setNetworkStatus(null);
      }
    });

    const unsubEvents = window.p2pBridge.onDaemonEvent((evt) => {
      switch (evt.event) {
        case 'network.statusChanged':
          setNetworkStatus(evt.payload);
          break;

        case 'message.received': {
          const msg = evt.payload;
          setMessagesByConv((prev) => ({
            ...prev,
            [msg.conversationId]: upsertOrderedMessage(prev[msg.conversationId] ?? [], msg)
          }));
          if (msg.conversationId !== selectedConvRef.current) {
            setUnreadCounts((prev) => ({
              ...prev,
              [msg.conversationId]: (prev[msg.conversationId] ?? 0) + 1
            }));
          }
          void refreshSidebar();
          void refreshNetworkStatus();
          break;
        }

        case 'message.deliveryStateChanged': {
          const { messageId, state } = evt.payload;
          setMessagesByConv((prev) => {
            let changed = false;
            const updated: Record<string, MessageDto[]> = {};
            for (const [convId, msgs] of Object.entries(prev)) {
              const nextMsgs = applyDeliveryStateUpdate(msgs, messageId, state);
              if (nextMsgs !== msgs) {
                changed = true;
              }
              updated[convId] = nextMsgs;
            }
            return changed ? updated : prev;
          });
          break;
        }

        case 'file.offerReceived': {
          const offer = evt.payload;
          const ownPeer = ownPeerIdRef.current;
          const convId = ownPeer
            ? directConversationId(ownPeer, offer.senderPeerId)
            : offer.senderPeerId;
          setIncomingOffers((prev) => {
            if (prev.some((existing) => existing.transferId === offer.transferId)) {
              return prev;
            }
            return [
              {
                transferId: offer.transferId,
                senderPeerId: offer.senderPeerId,
                fileName: offer.fileName,
                fileSize: offer.fileSize,
                conversationId: convId,
                receivedAt: Date.now(),
                chunksReceived: 0,
                totalChunks: 0,
                state: 'OFFERED'
              },
              ...prev
            ];
          });
          break;
        }

        case 'transfer.progress': {
          const prog = evt.payload;
          setIncomingOffers((prev) =>
            prev.map((item) =>
              item.transferId === prog.transferId
                ? {
                    ...item,
                    chunksReceived: prog.chunksReceived,
                    totalChunks: prog.totalChunks,
                    state: prog.state
                  }
                : item
            )
          );
          setOutgoingTransfers((prev) =>
            prev.map((item) =>
              item.transferId === prog.transferId
                ? {
                    ...item,
                    chunksReceived: prog.chunksReceived,
                    totalChunks: prog.totalChunks,
                    state: prog.state
                  }
                : item
            )
          );
          break;
        }
      }
    });

    return () => {
      unsubStatus();
      unsubEvents();
    };
  }, [bootstrapConnectedDaemon, refreshNetworkStatus, refreshSidebar]);

  useEffect(() => {
    if (!selectedConversationId || connStatus.phase !== 'connected') {
      return;
    }
    setUnreadCounts((prev) => {
      if (!prev[selectedConversationId]) {
        return prev;
      }
      const copy = { ...prev };
      delete copy[selectedConversationId];
      return copy;
    });
    void loadConversationHistory(selectedConversationId).catch((err) => {
      setActionError(err instanceof Error ? err.message : String(err));
    });
  }, [selectedConversationId, connStatus.phase, loadConversationHistory]);

  useEffect(() => {
    messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [activeMessages.length, selectedConversationId]);

  const handleConnect = async (profile: Partial<DaemonConnectionProfile>) => {
    const next = await window.p2pBridge.connect(profile);
    if (next.phase === 'error' && next.error) {
      throw new Error(next.error);
    }
  };

  const handleAddContact = async (code: string) => {
    const preview = decodeInvitePayload(code);
    if (identity && preview?.peerId === identity.peerId) {
      throw new Error('Cannot add your own invite code — share it with a peer instead.');
    }
    const alreadyKnown = preview
      ? contacts.find((c) => c.peerId === preview.peerId)
      : undefined;
    if (alreadyKnown) {
      if (identity) {
        setSelectedConversationId(directConversationId(identity.peerId, alreadyKnown.peerId));
      }
      throw new Error(
        `Already in contacts: ${alreadyKnown.displayName || preview?.displayName || shortPeerId(alreadyKnown.peerId)} (${shortPeerId(alreadyKnown.peerId)}).`
      );
    }

    const contact = await window.p2pBridge.callRpc<ContactDto>('contacts.add', {
      inviteCode: code
    });
    const matchedExisting = contacts.some((c) => c.peerId === contact.peerId);
    await Promise.all([refreshSidebar(), refreshNetworkStatus()]);
    if (identity) {
      setSelectedConversationId(directConversationId(identity.peerId, contact.peerId));
    }
    setActionNotice(
      matchedExisting
        ? `Contact already saved: ${contact.displayName || shortPeerId(contact.peerId)}`
        : `Added contact: ${contact.displayName || shortPeerId(contact.peerId)}`
    );
  };

  const handleSendMessage = async () => {
    if (!selectedConversationId || connStatus.phase !== 'connected') {
      return;
    }
    const text = composerText.trim();
    if (!text) {
      return;
    }
    setActionError(null);
    setSendingMessage(true);
    try {
      await window.p2pBridge.callRpc<{ messageId: string }>('messages.send', {
        conversationId: selectedConversationId,
        contentType: 'text/plain',
        content: text
      });
      setComposerText('');
      await Promise.all([
        loadConversationHistory(selectedConversationId),
        refreshSidebar(),
        refreshNetworkStatus()
      ]);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    } finally {
      setSendingMessage(false);
    }
  };

  const handleSendFile = async () => {
    if (!selectedConversationId || connStatus.phase !== 'connected') {
      return;
    }
    const picked = await window.p2pBridge.pickFileToSend();
    if (picked.canceled || !picked.filePath) {
      return;
    }
    setActionError(null);
    try {
      const res = await window.p2pBridge.callRpc<{ transferId: string }>('files.send', {
        conversationId: selectedConversationId,
        filePath: picked.filePath
      });
      setOutgoingTransfers((prev) => [
        {
          transferId: res.transferId,
          conversationId: selectedConversationId,
          fileName: picked.fileName ?? picked.filePath!,
          filePath: picked.filePath!,
          chunksReceived: 0,
          totalChunks: 0,
          state: 'OFFERED',
          startedAt: Date.now()
        },
        ...prev
      ]);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    }
  };

  const handleAcceptFileOffer = async (offer: FileOfferDto) => {
    const dest = await window.p2pBridge.pickSaveDestination(offer.fileName);
    if (dest.canceled || !dest.filePath) {
      return;
    }
    setActionError(null);
    try {
      await window.p2pBridge.callRpc('files.accept', {
        transferId: offer.transferId,
        savePath: dest.filePath
      });
      setIncomingOffers((prev) =>
        prev.map((item) =>
          item.transferId === offer.transferId
            ? { ...item, state: 'IN_PROGRESS', savePath: dest.filePath }
            : item
        )
      );
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    }
  };

  const dismissTransfer = (transferId: string) => {
    setIncomingOffers((prev) => prev.filter((item) => item.transferId !== transferId));
    setOutgoingTransfers((prev) => prev.filter((item) => item.transferId !== transferId));
  };

  const daemonConnected = connStatus.phase === 'connected';
  const relayOk = daemonConnected && (networkStatus?.relayConnected ?? false);
  const peerCount = networkStatus?.connectedPeerCount ?? 0;
  const peerWord = peerCount === 1 ? 'peer' : 'peers';
  const statusDotClass = !daemonConnected ? 'err' : relayOk ? 'ok' : 'warn';
  const statusLabel = !daemonConnected
    ? connStatus.phase === 'connecting'
      ? 'Connecting...'
      : 'Daemon offline'
    : relayOk
      ? `Relay connected (${peerCount} ${peerWord})`
      : `Direct only (${peerCount} ${peerWord})`;

  const visibleIncoming = incomingOffers.filter(
    (item) => !selectedConversationId || item.conversationId === selectedConversationId || item.state === 'OFFERED'
  );
  const visibleOutgoing = outgoingTransfers.filter(
    (item) => !selectedConversationId || item.conversationId === selectedConversationId
  );

  return (
    <div className="app-shell">
      <aside className="sidebar">
        <div className="identity-header">
          <div className="identity-top">
            <div>
              <div className="identity-name">{identity?.displayName ?? 'Not Connected'}</div>
              <div className="peer-id-chip mono">
                {identity ? shortPeerId(identity.peerId) : `${connStatus.profile.host}:${connStatus.profile.rpcPort}`}
              </div>
            </div>
            <button
              type="button"
              className="status-pill"
              onClick={() => setShowConnectModal(true)}
              title="Configure or reconnect node-daemon"
            >
              <span className={`dot ${statusDotClass}`} />
              <span>{daemonConnected ? `:${connStatus.profile.rpcPort}` : 'Connect'}</span>
            </button>
          </div>

          <div className="sidebar-actions">
            <button
              type="button"
              disabled={!daemonConnected}
              onClick={() => setShowInviteModal(true)}
            >
              My Invite
            </button>
            <button
              type="button"
              className="primary"
              disabled={!daemonConnected}
              onClick={() => setShowAddContactModal(true)}
            >
              + Add Contact
            </button>
          </div>
        </div>

        <div className="thread-section-title">Contacts & Chats ({threads.length})</div>

        <div className="thread-list">
          {threads.length === 0 ? (
            <div style={{ padding: '14px 12px', fontSize: 13, color: 'var(--text-muted)' }}>
              {daemonConnected
                ? 'No contacts yet. Click "+ Add Contact" to paste a friend’s invite code.'
                : 'Start node-daemon and connect above to load your contacts.'}
            </div>
          ) : (
            threads.map((thread) => {
              const unread = unreadCounts[thread.conversationId] ?? 0;
              return (
                <button
                  key={thread.conversationId}
                  type="button"
                  className={`thread-item ${selectedConversationId === thread.conversationId ? 'active' : ''}`}
                  onClick={() => setSelectedConversationId(thread.conversationId)}
                >
                  <div className="thread-title-row">
                    <span className="thread-name">{thread.title}</span>
                    {unread > 0 && <span className="badge-unread">{unread}</span>}
                  </div>
                  <div className="thread-sub mono">
                    <span>{thread.peerId ? shortPeerId(thread.peerId) : thread.type}</span>
                    <span>{thread.hasHistory ? 'Chat' : 'New contact'}</span>
                  </div>
                </button>
              );
            })
          )}
        </div>
      </aside>

      <main className="main-pane">
        <header className="topbar">
          <div className="topbar-left">
            <div className="topbar-title">
              {activeThread ? activeThread.title : 'P2P Encrypted Chat'}
            </div>
            <div className="topbar-sub mono">
              {activeThread?.peerId ?? statusLabel}
            </div>
          </div>

          <div className="topbar-right">
            <div className="status-pill">
              <span className={`dot ${statusDotClass}`} />
              <span>{statusLabel}</span>
            </div>
            <button type="button" onClick={() => setShowConnectModal(true)}>
              Daemon Settings
            </button>
          </div>
        </header>

        {!daemonConnected && (
          <div className="banner-warning">
            <span>
              {connStatus.error ??
                `Not connected to node-daemon at ${connStatus.profile.host}:${connStatus.profile.rpcPort}.`}
            </span>
            <button
              type="button"
              disabled={connStatus.phase === 'connecting'}
              onClick={() => void window.p2pBridge.connect(connStatus.profile)}
            >
              {connStatus.phase === 'connecting' ? 'Connecting...' : 'Retry'}
            </button>
          </div>
        )}

        {actionError && (
          <div className="banner-error">
            <span>{actionError}</span>
            <button type="button" onClick={() => setActionError(null)}>
              Dismiss
            </button>
          </div>
        )}

        {actionNotice && (
          <div className="banner-info">
            <span>{actionNotice}</span>
            <button type="button" onClick={() => setActionNotice(null)}>
              Dismiss
            </button>
          </div>
        )}

        <div className="messages-scroll">
          {!activeThread ? (
            <div className="empty-state">
              <h2>{daemonConnected ? 'Select a contact to start messaging' : 'Waiting for node-daemon'}</h2>
              <p>
                {daemonConnected
                  ? 'Messages and file transfers are end-to-end encrypted with Signal PQXDH + Double Ratchet inside your local node-daemon.'
                  : 'Launch node-daemon (./gradlew :node-daemon:runDaemon) or open Daemon Settings to point this window at a custom --rpc-port and --data-dir.'}
              </p>
            </div>
          ) : activeMessages.length === 0 ? (
            <div className="empty-state">
              <h2>Say hello to {activeThread.title}</h2>
              <p>
                Sending your first message establishes an encrypted PQXDH + Double Ratchet session automatically.
              </p>
            </div>
          ) : (
            activeMessages.map((msg) => {
              const outgoing = identity ? msg.senderPeerId === identity.peerId : false;
              return (
                <div key={msg.messageId} className={`msg-row ${outgoing ? 'outgoing' : 'incoming'}`}>
                  <div className="msg-bubble">{msg.content}</div>
                  <div className="msg-meta">
                    <span>{formatTimestamp(msg.hlcTimestamp)}</span>
                    {outgoing && <span className={`state-tag ${msg.state}`}>{msg.state}</span>}
                  </div>
                </div>
              );
            })
          )}
          <div ref={messagesEndRef} />
        </div>

        <TransferTray
          incoming={visibleIncoming}
          outgoing={visibleOutgoing}
          onAccept={handleAcceptFileOffer}
          onDismiss={dismissTransfer}
        />

        <div className="composer">
          <button
            type="button"
            disabled={!daemonConnected || !selectedConversationId}
            onClick={() => void handleSendFile()}
            title="Send an encrypted file"
          >
            Attach File
          </button>
          <textarea
            rows={1}
            disabled={!daemonConnected || !selectedConversationId}
            value={composerText}
            onChange={(e) => setComposerText(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                void handleSendMessage();
              }
            }}
            placeholder={
              !daemonConnected
                ? 'Connect to daemon first...'
                : !selectedConversationId
                  ? 'Choose a conversation on the left...'
                  : 'Write an encrypted message (Enter to send, Shift+Enter for newline)...'
            }
          />
          <button
            type="button"
            className="primary"
            disabled={!daemonConnected || !selectedConversationId || sendingMessage || !composerText.trim()}
            onClick={() => void handleSendMessage()}
          >
            {sendingMessage ? 'Sending...' : 'Send'}
          </button>
        </div>
      </main>

      <ConnectModal
        open={showConnectModal}
        status={connStatus}
        onClose={() => setShowConnectModal(false)}
        onConnect={handleConnect}
      />

      <AddContactModal
        open={showAddContactModal}
        onClose={() => setShowAddContactModal(false)}
        onAdd={handleAddContact}
      />

      <InviteModal
        open={showInviteModal}
        identity={identity}
        inviteCode={inviteCode}
        networkStatus={networkStatus}
        onClose={() => setShowInviteModal(false)}
        onCopy={(text) => window.p2pBridge.copyText(text)}
      />
    </div>
  );
}
