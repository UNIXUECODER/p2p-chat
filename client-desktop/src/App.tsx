import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  applyDeliveryStateUpdate,
  avatarHue,
  avatarInitials,
  describeFailureReason,
  directConversationId,
  hlcPhysicalMs,
  mergeChatThreads,
  normalizeHistoryResponse,
  shortPeerId,
  upsertOrderedMessage
} from '../shared/chatLogic';
import type {
  ConnectedPeerDto,
  ConnectionStatus,
  ContactAddResponseDto,
  ContactDto,
  ConversationDto,
  DaemonConnectionProfile,
  DeliveryState,
  FileOfferDto,
  IdentityDto,
  MessageDto,
  NetworkStatusDto,
  OutgoingTransferDto,
  SafetyNumberDto,
  SendFileResponseDto,
  SendMessageResponseDto
} from '../shared/types';
import { AddContactModal } from './components/AddContactModal';
import { ConnectModal } from './components/ConnectModal';
import { CreateIdentityModal } from './components/CreateIdentityModal';
import { InviteModal } from './components/InviteModal';
import { SecurityModal } from './components/SecurityModal';
import { TransferTray } from './components/TransferTray';

const HISTORY_PAGE_SIZE = 50;

function formatTime(hlcTimestamp: string): string {
  const ms = hlcPhysicalMs(hlcTimestamp);
  if (ms === null) {
    return '';
  }
  return new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
}

function formatDayLabel(hlcTimestamp: string): string | null {
  const ms = hlcPhysicalMs(hlcTimestamp);
  if (ms === null) {
    return null;
  }
  const d = new Date(ms);
  const now = new Date();
  const sameDay = (a: Date, b: Date) =>
    a.getFullYear() === b.getFullYear() &&
    a.getMonth() === b.getMonth() &&
    a.getDate() === b.getDate();

  if (sameDay(d, now)) {
    return 'Today';
  }
  const yesterday = new Date(now);
  yesterday.setDate(now.getDate() - 1);
  if (sameDay(d, yesterday)) {
    return 'Yesterday';
  }
  return d.toLocaleDateString([], { month: 'short', day: 'numeric', year: 'numeric' });
}

function renderDeliveryTick(state: DeliveryState): string {
  switch (state) {
    case 'SENDING':
      return 'Sending…';
    case 'SENT':
      return 'Sent ✓';
    case 'DELIVERED':
      return 'Delivered ✓✓';
    case 'READ':
      return 'Read ✓✓';
    case 'FAILED':
      return 'Not delivered';
  }
}

function avatarStyle(seed: string): React.CSSProperties {
  const hue = avatarHue(seed);
  return {
    background: `linear-gradient(135deg, hsl(${hue}, 68%, 44%), hsl(${(hue + 32) % 360}, 72%, 34%))`
  };
}

export default function App() {
  const [connStatus, setConnStatus] = useState<ConnectionStatus>({
    phase: 'connecting',
    profile: { host: '127.0.0.1', rpcPort: 9400, dataDir: '' },
    error: null
  });
  const [daemonUninitialized, setDaemonUninitialized] = useState(false);
  const [identity, setIdentity] = useState<IdentityDto | null>(null);
  const [inviteCode, setInviteCode] = useState<string | null>(null);
  const [networkStatus, setNetworkStatus] = useState<NetworkStatusDto | null>(null);
  const [connectedPeers, setConnectedPeers] = useState<ConnectedPeerDto[]>([]);
  const [contacts, setContacts] = useState<ContactDto[]>([]);
  const [conversations, setConversations] = useState<ConversationDto[]>([]);
  const [selectedConversationId, setSelectedConversationId] = useState<string | null>(null);
  const [messagesByConv, setMessagesByConv] = useState<Record<string, MessageDto[]>>({});
  const [nextBeforeByConv, setNextBeforeByConv] = useState<Record<string, string | null>>({});
  const [loadingOlderConv, setLoadingOlderConv] = useState<string | null>(null);
  const [unreadCounts, setUnreadCounts] = useState<Record<string, number>>({});
  const [incomingOffers, setIncomingOffers] = useState<FileOfferDto[]>([]);
  const [outgoingTransfers, setOutgoingTransfers] = useState<OutgoingTransferDto[]>([]);
  const [searchQuery, setSearchQuery] = useState('');
  const [composerText, setComposerText] = useState('');
  const [sendingMessage, setSendingMessage] = useState(false);
  const [retryingIds, setRetryingIds] = useState<Record<string, boolean>>({});
  const [dragActive, setDragActive] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [actionNotice, setActionNotice] = useState<string | null>(null);

  const [showConnectModal, setShowConnectModal] = useState(false);
  const [showAddContactModal, setShowAddContactModal] = useState(false);
  const [showInviteModal, setShowInviteModal] = useState(false);
  const [showSecurityModal, setShowSecurityModal] = useState(false);

  const selectedConvRef = useRef<string | null>(null);
  selectedConvRef.current = selectedConversationId;
  const ownPeerIdRef = useRef<string | null>(null);
  ownPeerIdRef.current = identity?.peerId ?? null;
  const messagesEndRef = useRef<HTMLDivElement | null>(null);

  const resetAllDaemonState = useCallback(() => {
    setDaemonUninitialized(false);
    setIdentity(null);
    setInviteCode(null);
    setNetworkStatus(null);
    setConnectedPeers([]);
    setContacts([]);
    setConversations([]);
    setSelectedConversationId(null);
    setMessagesByConv({});
    setNextBeforeByConv({});
    setUnreadCounts({});
    setIncomingOffers([]);
    setOutgoingTransfers([]);
    setActionError(null);
    setActionNotice(null);
  }, []);

  const threads = useMemo(
    () => mergeChatThreads(identity?.peerId ?? null, conversations, contacts, messagesByConv),
    [identity?.peerId, conversations, contacts, messagesByConv]
  );

  const filteredThreads = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q) {
      return threads;
    }
    return threads.filter(
      (t) =>
        t.title.toLowerCase().includes(q) ||
        (t.peerId && t.peerId.toLowerCase().includes(q)) ||
        (t.lastMessagePreview && t.lastMessagePreview.toLowerCase().includes(q))
    );
  }, [threads, searchQuery]);

  const activeThread = useMemo(
    () => threads.find((t) => t.conversationId === selectedConversationId) ?? null,
    [threads, selectedConversationId]
  );

  const peerStatusByPeerId = useMemo(() => {
    const map = new Map<string, ConnectedPeerDto>();
    for (const p of connectedPeers) {
      map.set(p.peerId, p);
    }
    return map;
  }, [connectedPeers]);

  const activePeerStatus = useMemo(
    () => (activeThread?.peerId ? peerStatusByPeerId.get(activeThread.peerId) ?? null : null),
    [activeThread?.peerId, peerStatusByPeerId]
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
      if (netStatus.state === 'UNINITIALIZED') {
        setDaemonUninitialized(true);
        return;
      }
      const peers = await window.p2pBridge.callRpc<ConnectedPeerDto[]>('network.connectedPeers');
      setConnectedPeers(peers);
    } catch {
      // Best-effort sync alongside push events
    }
  }, []);

  const refreshInviteCode = useCallback(async () => {
    try {
      const res = await window.p2pBridge.callRpc<{ inviteCode: string }>('identity.inviteCode');
      setInviteCode(res.inviteCode);
    } catch {
      // Ignore if still uninitialized
    }
  }, []);

  const markConversationReadQuietly = useCallback(async (conversationId: string, upToHlc?: string) => {
    try {
      const params: Record<string, unknown> = { conversationId };
      if (upToHlc) {
        params.upToHlcTimestamp = upToHlc;
      }
      await window.p2pBridge.callRpc('messages.markRead', params);
    } catch {
      // Best-effort read watermark sync
    }
  }, []);

  const loadConversationHistory = useCallback(
    async (conversationId: string, before?: string | null) => {
      const params: Record<string, unknown> = {
        conversationId,
        limit: HISTORY_PAGE_SIZE
      };
      if (before) {
        params.before = before;
      }
      const raw = await window.p2pBridge.callRpc<unknown>('messages.history', params);
      const page = normalizeHistoryResponse(raw);

      setMessagesByConv((prev) => {
        let merged = prev[conversationId] ?? [];
        for (const msg of page.messages) {
          merged = upsertOrderedMessage(merged, msg);
        }
        return { ...prev, [conversationId]: merged };
      });
      setNextBeforeByConv((prev) => ({
        ...prev,
        [conversationId]: page.nextBefore
      }));

      const ownPeer = ownPeerIdRef.current;
      const latestIncoming = [...page.messages]
        .reverse()
        .find((m) => ownPeer && m.senderPeerId !== ownPeer);
      if (!before && latestIncoming) {
        void markConversationReadQuietly(conversationId, latestIncoming.hlcTimestamp);
      }
    },
    [markConversationReadQuietly]
  );

  const bootstrapConnectedDaemon = useCallback(async () => {
    setActionError(null);
    try {
      const netStatus = await window.p2pBridge.callRpc<NetworkStatusDto>('network.status');
      setNetworkStatus(netStatus);
      if (netStatus.state === 'UNINITIALIZED') {
        setDaemonUninitialized(true);
        return;
      }

      setDaemonUninitialized(false);
      const [id, invite, peers] = await Promise.all([
        window.p2pBridge.callRpc<IdentityDto>('identity.get'),
        window.p2pBridge.callRpc<{ inviteCode: string }>('identity.inviteCode'),
        window.p2pBridge.callRpc<ConnectedPeerDto[]>('network.connectedPeers')
      ]);
      setIdentity(id);
      setInviteCode(invite.inviteCode);
      setConnectedPeers(peers);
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
      if (status.phase === 'connecting') {
        resetAllDaemonState();
      } else if (status.phase === 'connected') {
        resetAllDaemonState();
        void bootstrapConnectedDaemon();
      } else if (status.phase === 'disconnected' || status.phase === 'error') {
        setNetworkStatus(null);
        setConnectedPeers([]);
      }
    });

    const unsubEvents = window.p2pBridge.onDaemonEvent((evt) => {
      switch (evt.event) {
        case 'network.statusChanged':
          setNetworkStatus(evt.payload);
          if (evt.payload.state === 'READY') {
            void window.p2pBridge
              .callRpc<ConnectedPeerDto[]>('network.connectedPeers')
              .then(setConnectedPeers)
              .catch(() => {});
          }
          break;

        case 'message.received': {
          const msg = evt.payload;
          setMessagesByConv((prev) => ({
            ...prev,
            [msg.conversationId]: upsertOrderedMessage(prev[msg.conversationId] ?? [], msg)
          }));
          if (msg.conversationId === selectedConvRef.current) {
            void markConversationReadQuietly(msg.conversationId, msg.hlcTimestamp);
          } else {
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
          const { messageId, state, failureReason } = evt.payload;
          setMessagesByConv((prev) => {
            let changed = false;
            const updated: Record<string, MessageDto[]> = {};
            for (const [convId, msgs] of Object.entries(prev)) {
              const nextMsgs = applyDeliveryStateUpdate(msgs, messageId, state, failureReason);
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
                    state: prog.state,
                    failureReason: prog.state === 'IN_PROGRESS' || prog.state === 'COMPLETED' ? undefined : item.failureReason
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
  }, [
    bootstrapConnectedDaemon,
    markConversationReadQuietly,
    refreshNetworkStatus,
    refreshSidebar,
    resetAllDaemonState
  ]);

  useEffect(() => {
    if (!selectedConversationId || connStatus.phase !== 'connected' || daemonUninitialized) {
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
  }, [selectedConversationId, connStatus.phase, daemonUninitialized, loadConversationHistory]);

  useEffect(() => {
    messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, [activeMessages.length, selectedConversationId]);

  const handleConnect = async (profile: Partial<DaemonConnectionProfile>) => {
    const next = await window.p2pBridge.connect(profile);
    if (next.phase === 'error' && next.error) {
      throw new Error(next.error);
    }
  };

  const handleCreateIdentity = async (displayName: string) => {
    await window.p2pBridge.callRpc<IdentityDto>('identity.create', { displayName });
    await bootstrapConnectedDaemon();
    setActionNotice(`Identity "${displayName}" created and node initialized.`);
  };

  const handleAddContact = async (code: string, refreshExisting: boolean) => {
    const res = await window.p2pBridge.callRpc<ContactAddResponseDto>('contacts.add', {
      inviteCode: code,
      refresh: refreshExisting
    });
    await Promise.all([refreshSidebar(), refreshNetworkStatus()]);
    const targetConvId =
      res.conversationId ??
      (identity ? directConversationId(identity.peerId, res.peerId) : null);
    if (targetConvId) {
      setSelectedConversationId(targetConvId);
    }
    const label = res.displayName || shortPeerId(res.peerId);
    if (res.warnings && res.warnings.length > 0) {
      setActionError(`${label} added with warning: ${res.warnings.join(' • ')}`);
    } else {
      setActionNotice(
        refreshExisting
          ? `Refreshed route & discovery record for ${label}`
          : `Added contact: ${label}`
      );
    }
  };

  const handleSendMessage = async () => {
    if (!selectedConversationId || connStatus.phase !== 'connected' || !identity) {
      return;
    }
    const text = composerText.trim();
    if (!text) {
      return;
    }
    setActionError(null);
    setSendingMessage(true);
    setComposerText('');
    try {
      const res = await window.p2pBridge.callRpc<SendMessageResponseDto>('messages.send', {
        conversationId: selectedConversationId,
        contentType: 'text/plain',
        content: text
      });
      const nowStr = `${String(Date.now()).padStart(19, '0')}-0000000000-${identity.peerId}`;
      const optimistic: MessageDto = {
        messageId: res.messageId,
        conversationId: selectedConversationId,
        senderPeerId: identity.peerId,
        senderDeviceId: '0',
        hlcTimestamp: nowStr,
        contentType: 'text/plain',
        content: text,
        state: res.state ?? 'SENT',
        failureReason: res.failureReason
      };
      setMessagesByConv((prev) => ({
        ...prev,
        [selectedConversationId]: upsertOrderedMessage(prev[selectedConversationId] ?? [], optimistic)
      }));
      await Promise.all([
        loadConversationHistory(selectedConversationId),
        refreshSidebar(),
        refreshNetworkStatus()
      ]);
    } catch (err) {
      setComposerText(text);
      setActionError(err instanceof Error ? err.message : String(err));
    } finally {
      setSendingMessage(false);
    }
  };

  const handleRetryMessage = async (messageId: string) => {
    setRetryingIds((prev) => ({ ...prev, [messageId]: true }));
    setActionError(null);
    try {
      const res = await window.p2pBridge.callRpc<SendMessageResponseDto>('messages.retry', {
        messageId
      });
      setMessagesByConv((prev) => {
        const updated: Record<string, MessageDto[]> = {};
        for (const [convId, msgs] of Object.entries(prev)) {
          updated[convId] = msgs.map((m) =>
            m.messageId === messageId
              ? {
                  ...m,
                  state: res.state,
                  failureReason: res.state === 'FAILED' ? res.failureReason : undefined
                }
              : m
          );
        }
        return updated;
      });
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    } finally {
      setRetryingIds((prev) => {
        const copy = { ...prev };
        delete copy[messageId];
        return copy;
      });
    }
  };

  const handleLoadOlder = async () => {
    if (!selectedConversationId) {
      return;
    }
    const before = nextBeforeByConv[selectedConversationId];
    if (!before) {
      return;
    }
    setLoadingOlderConv(selectedConversationId);
    try {
      await loadConversationHistory(selectedConversationId, before);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    } finally {
      setLoadingOlderConv(null);
    }
  };

  const dispatchFileSend = async (filePath: string, fileName: string) => {
    if (!selectedConversationId || connStatus.phase !== 'connected') {
      return;
    }
    setActionError(null);
    try {
      const res = await window.p2pBridge.callRpc<SendFileResponseDto>('files.send', {
        conversationId: selectedConversationId,
        filePath
      });
      setOutgoingTransfers((prev) => [
        {
          transferId: res.transferId,
          conversationId: selectedConversationId,
          fileName,
          filePath,
          chunksReceived: 0,
          totalChunks: 0,
          state: 'OFFERED',
          startedAt: Date.now(),
          failureReason: res.failureReason
        },
        ...prev
      ]);
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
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
    await dispatchFileSend(picked.filePath, picked.fileName ?? picked.filePath);
  };

  const handleDropFile = async (e: React.DragEvent) => {
    e.preventDefault();
    setDragActive(false);
    if (!selectedConversationId || connStatus.phase !== 'connected' || daemonUninitialized) {
      return;
    }
    const files = Array.from(e.dataTransfer.files);
    for (const file of files) {
      const localPath = window.p2pBridge.getDroppedFilePath(file);
      if (localPath) {
        await dispatchFileSend(localPath, file.name || localPath);
      } else {
        setActionError('Could not read file path from drop event — use "Attach File" instead.');
      }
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

  const handleCancelTransfer = async (transferId: string) => {
    setActionError(null);
    try {
      await window.p2pBridge.callRpc('files.cancel', { transferId });
      setIncomingOffers((prev) =>
        prev.map((item) => (item.transferId === transferId ? { ...item, state: 'CANCELLED' } : item))
      );
      setOutgoingTransfers((prev) =>
        prev.map((item) => (item.transferId === transferId ? { ...item, state: 'CANCELLED' } : item))
      );
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    }
  };

  const dismissTransfer = (transferId: string) => {
    setIncomingOffers((prev) => prev.filter((item) => item.transferId !== transferId));
    setOutgoingTransfers((prev) => prev.filter((item) => item.transferId !== transferId));
  };

  const handleFetchSafetyNumber = useCallback((peerId: string) => {
    return window.p2pBridge.callRpc<SafetyNumberDto>('contacts.safetyNumber', { peerId });
  }, []);

  const handleToggleVerified = useCallback(
    async (peerId: string, verified: boolean) => {
      await window.p2pBridge.callRpc<ContactDto>('contacts.verify', { peerId, verified });
      await refreshSidebar();
    },
    [refreshSidebar]
  );

  const daemonConnected = connStatus.phase === 'connected';
  const daemonReady = daemonConnected && !daemonUninitialized;
  const relayState = networkStatus?.relayState;
  const relayOk = daemonReady && (networkStatus?.relayConnected ?? false);
  const peerCount = networkStatus?.connectedPeerCount ?? 0;
  const peerWord = peerCount === 1 ? 'peer' : 'peers';

  const statusDotClass = !daemonConnected
    ? 'err'
    : daemonUninitialized
      ? 'warn'
      : relayOk
        ? 'ok'
        : 'warn';

  const statusLabel = !daemonConnected
    ? connStatus.phase === 'connecting'
      ? 'Connecting…'
      : 'Daemon offline'
    : daemonUninitialized
      ? 'Setup required'
      : relayOk
        ? relayState === 'FAILED_OVER'
          ? `Backup relay (${peerCount} ${peerWord})`
          : `Relay connected (${peerCount} ${peerWord})`
        : relayState === 'CONNECTING'
          ? `Connecting to relay… (${peerCount} ${peerWord})`
          : `Direct only (${peerCount} ${peerWord})`;

  const visibleIncoming = incomingOffers.filter(
    (item) =>
      !selectedConversationId ||
      item.conversationId === selectedConversationId ||
      item.state === 'OFFERED'
  );
  const visibleOutgoing = outgoingTransfers.filter(
    (item) => !selectedConversationId || item.conversationId === selectedConversationId
  );

  const hasMoreHistory = Boolean(
    selectedConversationId && nextBeforeByConv[selectedConversationId]
  );

  return (
    <div className="app-shell">
      <aside className="sidebar">
        <div className="identity-header">
          <div className="identity-top">
            <div className="identity-user">
              <div
                className="avatar-circle"
                style={avatarStyle(identity?.peerId ?? String(connStatus.profile.rpcPort))}
              >
                {avatarInitials(identity?.displayName ?? 'P2P')}
              </div>
              <div style={{ minWidth: 0 }}>
                <div className="identity-name">
                  {identity?.displayName ?? (daemonUninitialized ? 'New Node' : 'Not Connected')}
                </div>
                <div className="peer-id-chip mono">
                  {identity
                    ? shortPeerId(identity.peerId)
                    : `${connStatus.profile.host}:${connStatus.profile.rpcPort}`}
                </div>
              </div>
            </div>
            <button
              type="button"
              className="status-pill"
              onClick={() => setShowConnectModal(true)}
              title="Configure or switch node-daemon connection"
            >
              <span className={`dot ${statusDotClass}`} />
              <span>{daemonConnected ? `:${connStatus.profile.rpcPort}` : 'Connect'}</span>
            </button>
          </div>

          <div className="sidebar-actions">
            <button
              type="button"
              disabled={!daemonReady}
              onClick={() => {
                void refreshInviteCode();
                setShowInviteModal(true);
              }}
            >
              My Invite & Node
            </button>
            <button
              type="button"
              className="primary"
              disabled={!daemonReady}
              onClick={() => setShowAddContactModal(true)}
            >
              + Add Contact
            </button>
          </div>
        </div>

        <div className="search-wrap">
          <input
            className="search-input"
            value={searchQuery}
            disabled={!daemonReady}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="Search contacts & chats…"
          />
        </div>

        <div className="thread-section-title">
          Contacts & Chats ({filteredThreads.length})
        </div>

        <div className="thread-list">
          {filteredThreads.length === 0 ? (
            <div style={{ padding: '14px 12px', fontSize: 13, color: 'var(--text-muted)' }}>
              {!daemonConnected
                ? 'Start node-daemon and connect above to load your encrypted vault.'
                : searchQuery.trim()
                  ? 'No contacts match your search.'
                  : 'No contacts yet. Click "+ Add Contact" to paste a friend’s invite code.'}
            </div>
          ) : (
            filteredThreads.map((thread) => {
              const unread = unreadCounts[thread.conversationId] ?? 0;
              const pStatus = thread.peerId ? peerStatusByPeerId.get(thread.peerId) : undefined;
              const pathBadge =
                pStatus?.pathStatus && pStatus.pathStatus !== 'UNKNOWN'
                  ? pStatus.pathStatus
                  : null;

              return (
                <button
                  key={thread.conversationId}
                  type="button"
                  className={`thread-item ${selectedConversationId === thread.conversationId ? 'active' : ''}`}
                  onClick={() => setSelectedConversationId(thread.conversationId)}
                >
                  <div
                    className="avatar-circle sm"
                    style={avatarStyle(thread.peerId ?? thread.conversationId)}
                  >
                    {avatarInitials(thread.title)}
                  </div>
                  <div className="thread-body">
                    <div className="thread-title-row">
                      <div className="thread-name-wrap">
                        <span className="thread-name">{thread.title}</span>
                        {thread.verified && (
                          <span className="verified-check" title="Safety number verified">
                            ✓
                          </span>
                        )}
                      </div>
                      {unread > 0 && <span className="badge-unread">{unread}</span>}
                    </div>
                    <div className="thread-sub">
                      <span className="thread-preview">
                        {thread.lastMessagePreview
                          ? thread.lastMessagePreview
                          : thread.peerId
                            ? shortPeerId(thread.peerId)
                            : 'Encrypted chat'}
                      </span>
                      {pathBadge && (
                        <span className={`path-chip ${pathBadge}`}>{pathBadge}</span>
                      )}
                    </div>
                  </div>
                </button>
              );
            })
          )}
        </div>
      </aside>

      <main
        className="main-pane"
        onDragOver={(e) => {
          if (daemonReady && selectedConversationId) {
            e.preventDefault();
            setDragActive(true);
          }
        }}
        onDragLeave={(e) => {
          if (e.currentTarget === e.target) {
            setDragActive(false);
          }
        }}
        onDrop={(e) => void handleDropFile(e)}
      >
        {dragActive && (
          <div className="drop-overlay">
            <div>Drop file to encrypt & offer to {activeThread?.title ?? 'peer'}</div>
            <div style={{ fontSize: 12, fontWeight: 400, color: 'var(--text-secondary)' }}>
              AES-256-GCM per-chunk AEAD + Signal Double Ratchet
            </div>
          </div>
        )}

        <header className="topbar">
          <div className="topbar-left">
            {activeThread && (
              <div
                className="avatar-circle sm"
                style={avatarStyle(activeThread.peerId ?? activeThread.conversationId)}
              >
                {avatarInitials(activeThread.title)}
              </div>
            )}
            <div className="topbar-title-group">
              <div className="topbar-title-row">
                <div className="topbar-title">
                  {activeThread ? activeThread.title : 'P2P Post-Quantum Encrypted Chat'}
                </div>
                {activeThread?.peerId && (
                  <button
                    type="button"
                    className={`verify-pill ${activeThread.verified ? 'verified' : 'unverified'}`}
                    onClick={() => setShowSecurityModal(true)}
                    title="Inspect 60-digit safety number & verify contact"
                  >
                    {activeThread.verified ? '✓ Verified' : 'Verify Safety Number'}
                  </button>
                )}
              </div>
              <div className="topbar-sub mono">
                {activeThread?.peerId
                  ? `${shortPeerId(activeThread.peerId)}${
                      activePeerStatus?.pathStatus ? ` • ${activePeerStatus.pathStatus}` : ''
                    }`
                  : statusLabel}
              </div>
            </div>
          </div>

          <div className="topbar-right">
            <div className="status-pill" title={networkStatus?.activeRelay ?? 'No active relay'}>
              <span className={`dot ${statusDotClass}`} />
              <span>{statusLabel}</span>
            </div>
            <button type="button" onClick={() => setShowConnectModal(true)}>
              Daemon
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
              {connStatus.phase === 'connecting' ? 'Connecting…' : 'Retry'}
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
              <div className="encryption-chip">PQXDH (X25519 + Kyber-1024) • Double Ratchet</div>
              <h2>
                {daemonReady ? 'Select a contact to start messaging' : 'Waiting for node-daemon'}
              </h2>
              <p>
                {daemonReady
                  ? 'Every message and file chunk is encrypted end-to-end inside your local vault before touching TCP or a cloud relay.'
                  : 'Launch node-daemon (./gradlew :node-daemon:runDaemon) or open Daemon settings to connect to a custom port and data directory.'}
              </p>
            </div>
          ) : activeMessages.length === 0 ? (
            <div className="empty-state">
              <div className="encryption-chip">End-to-End Encrypted Direct Channel</div>
              <h2>Say hello to {activeThread.title}</h2>
              <p>
                Your first message automatically establishes a post-quantum PQXDH + Double Ratchet
                session and verifies Ed25519 identity binding. You can also drag and drop files
                here.
              </p>
            </div>
          ) : (
            <>
              {hasMoreHistory && (
                <div className="load-older-wrap">
                  <button
                    type="button"
                    className="btn-compact"
                    disabled={loadingOlderConv === selectedConversationId}
                    onClick={() => void handleLoadOlder()}
                  >
                    {loadingOlderConv === selectedConversationId
                      ? 'Loading older messages…'
                      : 'Load older messages'}
                  </button>
                </div>
              )}
              {activeMessages.map((msg, idx) => {
                const outgoing = identity ? msg.senderPeerId === identity.peerId : false;
                const dayLabel = formatDayLabel(msg.hlcTimestamp);
                const prevDayLabel =
                  idx > 0 ? formatDayLabel(activeMessages[idx - 1].hlcTimestamp) : null;
                const showDayDivider = Boolean(dayLabel && dayLabel !== prevDayLabel);

                return (
                  <React.Fragment key={msg.messageId}>
                    {showDayDivider && (
                      <div className="date-divider">
                        <span>{dayLabel}</span>
                      </div>
                    )}
                    <div
                      className={`msg-row ${outgoing ? 'outgoing' : 'incoming'} ${
                        msg.state === 'FAILED' ? 'failed' : ''
                      }`}
                    >
                      <div className="msg-bubble">{msg.content}</div>
                      <div className="msg-meta">
                        <span>{formatTime(msg.hlcTimestamp)}</span>
                        {outgoing && (
                          <span
                            className={`state-tag ${msg.state}`}
                            title={
                              msg.state === 'FAILED'
                                ? describeFailureReason(msg.failureReason)
                                : msg.state
                            }
                          >
                            {msg.state === 'FAILED'
                              ? describeFailureReason(msg.failureReason)
                              : renderDeliveryTick(msg.state)}
                          </span>
                        )}
                        {outgoing && msg.state === 'FAILED' && (
                          <button
                            type="button"
                            className="retry-btn"
                            disabled={Boolean(retryingIds[msg.messageId])}
                            onClick={() => void handleRetryMessage(msg.messageId)}
                          >
                            {retryingIds[msg.messageId] ? 'Retrying…' : 'Retry'}
                          </button>
                        )}
                      </div>
                    </div>
                  </React.Fragment>
                );
              })}
            </>
          )}
          <div ref={messagesEndRef} />
        </div>

        <TransferTray
          incoming={visibleIncoming}
          outgoing={visibleOutgoing}
          onAccept={handleAcceptFileOffer}
          onCancel={handleCancelTransfer}
          onDismiss={dismissTransfer}
        />

        <div className="composer">
          <button
            type="button"
            disabled={!daemonReady || !selectedConversationId}
            onClick={() => void handleSendFile()}
            title="Attach & encrypt a file (or drag & drop)"
          >
            Attach File
          </button>
          <textarea
            rows={1}
            disabled={!daemonReady || !selectedConversationId}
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
                ? 'Connect to daemon first…'
                : daemonUninitialized
                  ? 'Create your identity to begin…'
                  : !selectedConversationId
                    ? 'Choose a conversation on the left…'
                    : 'Write an encrypted message (Enter to send, Shift+Enter for newline)…'
            }
          />
          <button
            type="button"
            className="primary"
            disabled={
              !daemonReady || !selectedConversationId || sendingMessage || !composerText.trim()
            }
            onClick={() => void handleSendMessage()}
          >
            {sendingMessage ? 'Sending…' : 'Send'}
          </button>
        </div>
      </main>

      <CreateIdentityModal
        open={daemonConnected && daemonUninitialized && !showConnectModal}
        onCreate={handleCreateIdentity}
        onOpenConnectSettings={() => setShowConnectModal(true)}
      />

      <ConnectModal
        open={showConnectModal}
        status={connStatus}
        onClose={() => setShowConnectModal(false)}
        onConnect={handleConnect}
      />

      <AddContactModal
        open={showAddContactModal}
        existingContacts={contacts}
        ownPeerId={identity?.peerId ?? null}
        onClose={() => setShowAddContactModal(false)}
        onAdd={handleAddContact}
      />

      <InviteModal
        open={showInviteModal}
        identity={identity}
        inviteCode={inviteCode}
        networkStatus={networkStatus}
        onRefreshInvite={refreshInviteCode}
        onClose={() => setShowInviteModal(false)}
        onCopy={(text) => window.p2pBridge.copyText(text)}
      />

      <SecurityModal
        open={showSecurityModal}
        peerId={activeThread?.peerId ?? null}
        peerTitle={activeThread?.title ?? 'Peer'}
        verified={activeThread?.verified ?? false}
        peerRouteStatus={activePeerStatus}
        onClose={() => setShowSecurityModal(false)}
        onFetchSafetyNumber={handleFetchSafetyNumber}
        onToggleVerified={handleToggleVerified}
        onCopy={(text) => window.p2pBridge.copyText(text)}
      />
    </div>
  );
}
