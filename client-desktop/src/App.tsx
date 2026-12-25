import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  applyDeliveryStateUpdate,
  avatarHue,
  avatarInitials,
  describeFailureReason,
  directConversationId,
  hlcPhysicalMs,
  hydrateFileTransfers,
  mergeChatThreads,
  normalizeHistoryResponse,
  resolveDirectPeerId,
  shortPeerId,
  upsertOrderedMessage
} from '../shared/chatLogic';
import type {
  BlockedPeerDto,
  ConnectedPeerDto,
  ConnectionStatus,
  ContactAddResponseDto,
  ContactDto,
  ConversationDto,
  DaemonConnectionProfile,
  DaemonLifecycleState,
  DeliveryState,
  FileOfferDto,
  HandleResolveDto,
  IdentityDto,
  InviteInfoDto,
  MessageDto,
  NetworkStatusDto,
  OutgoingTransferDto,
  PersistedFileTransferDto,
  ResetSessionResponseDto,
  SafetyNumberDto,
  SendFileResponseDto,
  SendMessageResponseDto,
  VaultStatusDto
} from '../shared/types';
import { AddContactModal } from './components/AddContactModal';
import { ConnectModal } from './components/ConnectModal';
import { CreateIdentityModal } from './components/CreateIdentityModal';
import { InviteModal } from './components/InviteModal';
import { SecurityModal } from './components/SecurityModal';
import { TransferTray } from './components/TransferTray';
import { VaultModal } from './components/VaultModal';

const HISTORY_PAGE_SIZE = 50;
const SIDEBAR_PREVIEW_LIMIT = 25;

function isWindowFocused(): boolean {
  return document.visibilityState === 'visible' && document.hasFocus();
}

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
  const [daemonState, setDaemonState] = useState<DaemonLifecycleState>('READY');
  const [vaultStatus, setVaultStatus] = useState<VaultStatusDto | null>(null);
  const [identity, setIdentity] = useState<IdentityDto | null>(null);
  const [inviteInfo, setInviteInfo] = useState<InviteInfoDto | null>(null);
  const [networkStatus, setNetworkStatus] = useState<NetworkStatusDto | null>(null);
  const [connectedPeers, setConnectedPeers] = useState<ConnectedPeerDto[]>([]);
  const [contacts, setContacts] = useState<ContactDto[]>([]);
  const [conversations, setConversations] = useState<ConversationDto[]>([]);
  const [blockedPeers, setBlockedPeers] = useState<BlockedPeerDto[]>([]);
  const [untrustedPeers, setUntrustedPeers] = useState<Record<string, boolean>>({});
  const [selectedConversationId, setSelectedConversationId] = useState<string | null>(null);
  const [messagesByConv, setMessagesByConv] = useState<Record<string, MessageDto[]>>({});
  const [nextBeforeByConv, setNextBeforeByConv] = useState<Record<string, string | null>>({});
  const [loadingOlderConv, setLoadingOlderConv] = useState<string | null>(null);
  const [unreadCounts, setUnreadCounts] = useState<Record<string, number>>({});
  const [incomingOffers, setIncomingOffers] = useState<FileOfferDto[]>([]);
  const [outgoingTransfers, setOutgoingTransfers] = useState<OutgoingTransferDto[]>([]);
  const [replyingTo, setReplyingTo] = useState<MessageDto | null>(null);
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
  const [showVaultModal, setShowVaultModal] = useState(false);

  const selectedConvRef = useRef<string | null>(null);
  selectedConvRef.current = selectedConversationId;
  const ownPeerIdRef = useRef<string | null>(null);
  ownPeerIdRef.current = identity?.peerId ?? null;
  const messagesByConvRef = useRef<Record<string, MessageDto[]>>({});
  messagesByConvRef.current = messagesByConv;
  const lastMarkedReadHlcRef = useRef<Record<string, string>>({});
  const dismissedTransferIdsRef = useRef<Set<string>>(new Set());

  const messagesScrollRef = useRef<HTMLDivElement | null>(null);
  const messagesEndRef = useRef<HTMLDivElement | null>(null);
  const composerRef = useRef<HTMLTextAreaElement | null>(null);
  const scrollRestoreRef = useRef<{ scrollHeight: number; scrollTop: number } | null>(null);
  const lastRenderedConvRef = useRef<string | null>(null);
  const lastTailMessageIdRef = useRef<string | null>(null);

  const daemonUninitialized = daemonState === 'UNINITIALIZED';
  const daemonLocked = daemonState === 'LOCKED';
  const daemonConnected = connStatus.phase === 'connected';
  const daemonReady = daemonConnected && daemonState === 'READY';

  const resetAllDaemonState = useCallback(() => {
    setDaemonState('READY');
    setVaultStatus(null);
    setIdentity(null);
    setInviteInfo(null);
    setNetworkStatus(null);
    setConnectedPeers([]);
    setContacts([]);
    setConversations([]);
    setBlockedPeers([]);
    setUntrustedPeers({});
    setSelectedConversationId(null);
    setMessagesByConv({});
    setNextBeforeByConv({});
    setUnreadCounts({});
    setIncomingOffers([]);
    setOutgoingTransfers([]);
    setReplyingTo(null);
    setActionError(null);
    setActionNotice(null);
    setShowVaultModal(false);
    lastMarkedReadHlcRef.current = {};
    dismissedTransferIdsRef.current.clear();
  }, []);

  const blockedPeerIds = useMemo(() => new Set(blockedPeers.map((b) => b.peerId)), [blockedPeers]);

  const threads = useMemo(
    () =>
      mergeChatThreads(
        identity?.peerId ?? null,
        conversations,
        contacts,
        messagesByConv,
        blockedPeerIds
      ),
    [identity?.peerId, conversations, contacts, messagesByConv, blockedPeerIds]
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

  const activePeerBlocked = Boolean(activeThread?.peerId && blockedPeerIds.has(activeThread.peerId));
  const activePeerUntrusted = Boolean(activeThread?.peerId && untrustedPeers[activeThread.peerId]);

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

  const activeMessageById = useMemo(() => {
    const map = new Map<string, MessageDto>();
    for (const msg of activeMessages) {
      map.set(msg.messageId, msg);
    }
    return map;
  }, [activeMessages]);

  const refreshSidebar = useCallback(async () => {
    const [contactList, conversationList] = await Promise.all([
      window.p2pBridge.callRpc<ContactDto[]>('contacts.list'),
      window.p2pBridge.callRpc<ConversationDto[]>('conversations.list')
    ]);
    setContacts(contactList);
    setConversations(conversationList);
    return { contactList, conversationList };
  }, []);

  const refreshBlockedPeers = useCallback(async () => {
    try {
      const list = await window.p2pBridge.callRpc<BlockedPeerDto[]>('contacts.blockedList');
      setBlockedPeers(list);
    } catch {
      // Best-effort sync
    }
  }, []);

  const refreshFileTransfers = useCallback(
    async (ownPeerOverride?: string | null): Promise<PersistedFileTransferDto[]> => {
      try {
        const persisted = await window.p2pBridge.callRpc<PersistedFileTransferDto[]>('files.list');
        const ownPeer = ownPeerOverride !== undefined ? ownPeerOverride : ownPeerIdRef.current;
        setIncomingOffers((prevIn) => {
          const next = hydrateFileTransfers(
            ownPeer,
            persisted,
            prevIn,
            [],
            dismissedTransferIdsRef.current
          );
          return next.incoming;
        });
        setOutgoingTransfers((prevOut) => {
          const next = hydrateFileTransfers(
            ownPeer,
            persisted,
            [],
            prevOut,
            dismissedTransferIdsRef.current
          );
          return next.outgoing;
        });
        return persisted;
      } catch {
        return [];
      }
    },
    []
  );

  const refreshNetworkStatus = useCallback(async () => {
    try {
      const netStatus = await window.p2pBridge.callRpc<NetworkStatusDto>('network.status');
      setNetworkStatus(netStatus);
      if (netStatus.state === 'UNINITIALIZED') {
        setDaemonState('UNINITIALIZED');
        return;
      }
      if (netStatus.state === 'LOCKED') {
        setDaemonState('LOCKED');
        return;
      }
      setDaemonState('READY');
      const peers = await window.p2pBridge.callRpc<ConnectedPeerDto[]>('network.connectedPeers');
      setConnectedPeers(peers);
    } catch {
      // Best-effort sync alongside push events
    }
  }, []);

  const refreshInviteInfo = useCallback(async () => {
    try {
      const res = await window.p2pBridge.callRpc<InviteInfoDto>('identity.inviteCode');
      setInviteInfo(res);
    } catch {
      // Ignore if still uninitialized or locked
    }
  }, []);

  const markConversationReadQuietly = useCallback(async (conversationId: string, upToHlc?: string) => {
    if (upToHlc && lastMarkedReadHlcRef.current[conversationId] === upToHlc) {
      return;
    }
    try {
      const params: Record<string, unknown> = { conversationId };
      if (upToHlc) {
        params.upToHlcTimestamp = upToHlc;
      }
      await window.p2pBridge.callRpc('messages.markRead', params);
      if (upToHlc) {
        lastMarkedReadHlcRef.current[conversationId] = upToHlc;
      }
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
      if (ownPeer && page.messages.some((m) => m.senderPeerId === ownPeer && m.failureReason === 'UNTRUSTED_IDENTITY')) {
        const remotePeer = resolveDirectPeerId(conversationId, ownPeer);
        if (remotePeer) {
          setUntrustedPeers((prev) => (prev[remotePeer] ? prev : { ...prev, [remotePeer]: true }));
        }
      }

      const latestIncoming = [...page.messages]
        .reverse()
        .find((m) => ownPeer && m.senderPeerId !== ownPeer);
      if (!before && latestIncoming && isWindowFocused()) {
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
        setDaemonState('UNINITIALIZED');
        return;
      }
      if (netStatus.state === 'LOCKED') {
        setDaemonState('LOCKED');
        try {
          const vs = await window.p2pBridge.callRpc<VaultStatusDto>('vault.status');
          setVaultStatus(vs);
        } catch {
          // Best-effort vault status read
        }
        return;
      }

      setDaemonState('READY');
      const [id, invite, vs, peers, contactList, conversationList, blockedList, persistedFiles] =
        await Promise.all([
          window.p2pBridge.callRpc<IdentityDto>('identity.get'),
          window.p2pBridge.callRpc<InviteInfoDto>('identity.inviteCode'),
          window.p2pBridge.callRpc<VaultStatusDto>('vault.status'),
          window.p2pBridge.callRpc<ConnectedPeerDto[]>('network.connectedPeers'),
          window.p2pBridge.callRpc<ContactDto[]>('contacts.list'),
          window.p2pBridge.callRpc<ConversationDto[]>('conversations.list'),
          window.p2pBridge.callRpc<BlockedPeerDto[]>('contacts.blockedList'),
          window.p2pBridge.callRpc<PersistedFileTransferDto[]>('files.list')
        ]);
      setIdentity(id);
      setInviteInfo(invite);
      setVaultStatus(vs);
      setConnectedPeers(peers);
      setContacts(contactList);
      setConversations(conversationList);
      setBlockedPeers(blockedList);

      const hydrated = hydrateFileTransfers(
        id.peerId,
        persistedFiles,
        [],
        [],
        dismissedTransferIdsRef.current
      );
      setIncomingOffers(hydrated.incoming);
      setOutgoingTransfers(hydrated.outgoing);

      // Eagerly fetch the latest single message per conversation for sidebar previews & sort order.
      const toPreview = conversationList
        .slice(0, SIDEBAR_PREVIEW_LIMIT)
        .filter((conv) => !(conv.conversationId in messagesByConvRef.current));
      if (toPreview.length > 0) {
        const results = await Promise.allSettled(
          toPreview.map(async (conv) => {
            const raw = await window.p2pBridge.callRpc<unknown>('messages.history', {
              conversationId: conv.conversationId,
              limit: 1
            });
            return { conversationId: conv.conversationId, page: normalizeHistoryResponse(raw) };
          })
        );
        setMessagesByConv((prev) => {
          let changed = false;
          const next = { ...prev };
          for (const res of results) {
            if (res.status !== 'fulfilled') {
              continue;
            }
            const { conversationId, page } = res.value;
            if (page.messages.length === 0) {
              continue;
            }
            let merged = next[conversationId] ?? [];
            for (const msg of page.messages) {
              merged = upsertOrderedMessage(merged, msg);
            }
            next[conversationId] = merged;
            changed = true;
          }
          return changed ? next : prev;
        });
      }
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    }
  }, []);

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
          if (evt.payload.state) {
            setDaemonState(evt.payload.state);
          }
          if (evt.payload.state === 'READY') {
            void window.p2pBridge
              .callRpc<ConnectedPeerDto[]>('network.connectedPeers')
              .then(setConnectedPeers)
              .catch(() => {});
            void refreshSidebar().catch(() => {});
          }
          break;

        case 'message.received': {
          const msg = evt.payload;
          setMessagesByConv((prev) => ({
            ...prev,
            [msg.conversationId]: upsertOrderedMessage(prev[msg.conversationId] ?? [], msg)
          }));
          if (msg.conversationId === selectedConvRef.current && isWindowFocused()) {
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
          if (state === 'FAILED' && failureReason === 'UNTRUSTED_IDENTITY') {
            const ownPeer = ownPeerIdRef.current;
            if (ownPeer) {
              for (const [convId, msgs] of Object.entries(messagesByConvRef.current)) {
                if (msgs.some((m) => m.messageId === messageId)) {
                  const remotePeer = resolveDirectPeerId(convId, ownPeer);
                  if (remotePeer) {
                    setUntrustedPeers((prev) => ({ ...prev, [remotePeer]: true }));
                  }
                  break;
                }
              }
            }
          }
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

        case 'security.identityChanged': {
          const { peerId } = evt.payload;
          if (peerId) {
            setUntrustedPeers((prev) => ({ ...prev, [peerId]: true }));
            setActionError(
              `Security alert: ${shortPeerId(peerId)}'s identity key changed. Outbound messages are held — click "Verify Safety Number" to review & reset the session.`
            );
          }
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
                    failureReason:
                      prog.state === 'IN_PROGRESS' || prog.state === 'COMPLETED'
                        ? undefined
                        : item.failureReason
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

  // Clear unread badge & send read receipt when the user refocuses the window on an active thread.
  useEffect(() => {
    const handleFocusSync = () => {
      const convId = selectedConvRef.current;
      const ownPeer = ownPeerIdRef.current;
      if (!convId || !ownPeer || !daemonReady || !isWindowFocused()) {
        return;
      }
      setUnreadCounts((prev) => {
        if (!prev[convId]) {
          return prev;
        }
        const copy = { ...prev };
        delete copy[convId];
        return copy;
      });
      const msgs = messagesByConvRef.current[convId] ?? [];
      const latestIncoming = [...msgs].reverse().find((m) => m.senderPeerId !== ownPeer);
      if (latestIncoming) {
        void markConversationReadQuietly(convId, latestIncoming.hlcTimestamp);
      }
    };
    window.addEventListener('focus', handleFocusSync);
    document.addEventListener('visibilitychange', handleFocusSync);
    return () => {
      window.removeEventListener('focus', handleFocusSync);
      document.removeEventListener('visibilitychange', handleFocusSync);
    };
  }, [daemonReady, markConversationReadQuietly]);

  // Always clear drag overlay if the drag ends outside the Electron window.
  useEffect(() => {
    if (!dragActive) {
      return;
    }
    const clearDrag = () => setDragActive(false);
    window.addEventListener('dragend', clearDrag);
    window.addEventListener('drop', clearDrag);
    return () => {
      window.removeEventListener('dragend', clearDrag);
      window.removeEventListener('drop', clearDrag);
    };
  }, [dragActive]);

  useEffect(() => {
    setReplyingTo(null);
    if (!selectedConversationId || !daemonReady) {
      return;
    }
    if (isWindowFocused()) {
      setUnreadCounts((prev) => {
        if (!prev[selectedConversationId]) {
          return prev;
        }
        const copy = { ...prev };
        delete copy[selectedConversationId];
        return copy;
      });
    }
    void loadConversationHistory(selectedConversationId).catch((err) => {
      setActionError(err instanceof Error ? err.message : String(err));
    });
  }, [selectedConversationId, daemonReady, loadConversationHistory]);

  // Preserve viewport position when prepending older history; scroll to bottom on thread switch or new tail message.
  useLayoutEffect(() => {
    const scrollEl = messagesScrollRef.current;
    const saved = scrollRestoreRef.current;
    const tailId = activeMessages.length > 0 ? activeMessages[activeMessages.length - 1].messageId : null;
    const switchedConv = selectedConversationId !== lastRenderedConvRef.current;

    if (saved && scrollEl && !switchedConv) {
      scrollEl.scrollTop = scrollEl.scrollHeight - saved.scrollHeight + saved.scrollTop;
      scrollRestoreRef.current = null;
    } else if (switchedConv || (tailId && tailId !== lastTailMessageIdRef.current)) {
      messagesEndRef.current?.scrollIntoView({ behavior: switchedConv ? 'auto' : 'smooth' });
    }

    lastRenderedConvRef.current = selectedConversationId;
    lastTailMessageIdRef.current = tailId;
  }, [activeMessages, selectedConversationId]);

  const handleConnect = async (profile: Partial<DaemonConnectionProfile>) => {
    const next = await window.p2pBridge.connect(profile);
    if (next.phase === 'error' && next.error) {
      throw new Error(next.error);
    }
  };

  const handleCreateIdentity = async (displayName: string, passphrase?: string) => {
    const params: Record<string, unknown> = { displayName };
    if (passphrase) {
      params.passphrase = passphrase;
    }
    await window.p2pBridge.callRpc<IdentityDto>('identity.create', params);
    await bootstrapConnectedDaemon();
    setActionNotice(
      passphrase
        ? `Identity "${displayName}" created with passphrase-protected vault.`
        : `Identity "${displayName}" created and node initialized.`
    );
  };

  const handleUnlockVault = async (passphrase: string) => {
    await window.p2pBridge.callRpc<VaultStatusDto>('vault.unlock', { passphrase });
    await bootstrapConnectedDaemon();
    setActionNotice('Vault unlocked and P2P runtime started.');
  };

  const handleSetPassphrase = async (currentPassphrase: string | null, newPassphrase: string | null) => {
    const params: Record<string, unknown> = {};
    if (currentPassphrase !== null) {
      params.currentPassphrase = currentPassphrase;
    }
    params.newPassphrase = newPassphrase ?? '';
    const updated = await window.p2pBridge.callRpc<VaultStatusDto>('vault.setPassphrase', params);
    setVaultStatus(updated);
  };

  const handleSaveHandle = async (handle: string | null) => {
    const updated = await window.p2pBridge.callRpc<IdentityDto>('identity.setHandle', {
      handle: handle ?? ''
    });
    setIdentity(updated);
    await refreshInviteInfo();
  };

  const handleResolveHandle = useCallback(
    (handle: string, discoveryAddress?: string | null) => {
      const params: Record<string, unknown> = { handle };
      if (discoveryAddress) {
        params.discoveryAddress = discoveryAddress;
      }
      return window.p2pBridge.callRpc<HandleResolveDto>('contacts.resolveHandle', params);
    },
    []
  );

  const handleAddContact = async (
    input: string,
    refreshExisting: boolean,
    discoveryOverride?: string | null
  ) => {
    const params: Record<string, unknown> = discoveryOverride
      ? { handle: input, discoveryAddress: discoveryOverride, refresh: refreshExisting }
      : { inviteCode: input, refresh: refreshExisting };
    const res = await window.p2pBridge.callRpc<ContactAddResponseDto>('contacts.add', params);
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
    if (!selectedConversationId || !daemonReady || !identity || activePeerBlocked) {
      return;
    }
    const text = composerText.trim();
    if (!text) {
      return;
    }
    const replyTarget = replyingTo;
    setActionError(null);
    setSendingMessage(true);
    setComposerText('');
    setReplyingTo(null);
    try {
      const params: Record<string, unknown> = {
        conversationId: selectedConversationId,
        contentType: 'text/plain',
        content: text
      };
      if (replyTarget) {
        params.replyToMessageId = replyTarget.messageId;
      }
      const res = await window.p2pBridge.callRpc<SendMessageResponseDto>('messages.send', params);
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
        replyToMessageId: replyTarget?.messageId ?? null,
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
      setReplyingTo(replyTarget);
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
    if (messagesScrollRef.current) {
      scrollRestoreRef.current = {
        scrollHeight: messagesScrollRef.current.scrollHeight,
        scrollTop: messagesScrollRef.current.scrollTop
      };
    }
    setLoadingOlderConv(selectedConversationId);
    try {
      await loadConversationHistory(selectedConversationId, before);
    } catch (err) {
      scrollRestoreRef.current = null;
      setActionError(err instanceof Error ? err.message : String(err));
    } finally {
      setLoadingOlderConv(null);
    }
  };

  const dispatchFileSend = async (filePath: string, fileName: string) => {
    if (!selectedConversationId || !daemonReady || activePeerBlocked) {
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
      void refreshFileTransfers();
    } catch (err) {
      setActionError(err instanceof Error ? err.message : String(err));
    }
  };

  const handleSendFile = async () => {
    if (!selectedConversationId || !daemonReady || activePeerBlocked) {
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
    if (!selectedConversationId || !daemonReady || activePeerBlocked) {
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
      const persisted = await refreshFileTransfers();
      const after = persisted.find((tx) => tx.transferId === offer.transferId);
      if (!after || after.state === 'CANCELLED' || after.state === 'OFFERED') {
        setActionError(
          'This file offer is no longer active (expired or daemon restarted). Ask your contact to re-send the file.'
        );
      }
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
    dismissedTransferIdsRef.current.add(transferId);
    setIncomingOffers((prev) => prev.filter((item) => item.transferId !== transferId));
    setOutgoingTransfers((prev) => prev.filter((item) => item.transferId !== transferId));
  };

  const handleOpenFile = useCallback(async (filePath: string) => {
    const err = await window.p2pBridge.openPath(filePath);
    if (err) {
      setActionError(`Could not open file: ${err}`);
    }
  }, []);

  const handleShowInFolder = useCallback(async (filePath: string) => {
    await window.p2pBridge.showItemInFolder(filePath);
  }, []);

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

  const handleResetSession = useCallback(
    async (peerId: string): Promise<ResetSessionResponseDto> => {
      const res = await window.p2pBridge.callRpc<ResetSessionResponseDto>('contacts.resetSession', {
        peerId
      });
      setUntrustedPeers((prev) => {
        if (!prev[peerId]) {
          return prev;
        }
        const copy = { ...prev };
        delete copy[peerId];
        return copy;
      });
      setActionError(null);
      await Promise.all([refreshSidebar(), refreshNetworkStatus()]);
      return res;
    },
    [refreshNetworkStatus, refreshSidebar]
  );

  const handleToggleBlocked = useCallback(
    async (peerId: string, block: boolean) => {
      if (block) {
        await window.p2pBridge.callRpc('contacts.block', { peerId });
      } else {
        await window.p2pBridge.callRpc('contacts.unblock', { peerId });
      }
      await Promise.all([refreshBlockedPeers(), refreshFileTransfers()]);
    },
    [refreshBlockedPeers, refreshFileTransfers]
  );

  const relayState = networkStatus?.relayState;
  const relayOk = daemonReady && (networkStatus?.relayConnected ?? false);
  const peerCount = networkStatus?.connectedPeerCount ?? 0;
  const peerWord = peerCount === 1 ? 'peer' : 'peers';

  const statusDotClass = !daemonConnected
    ? 'err'
    : daemonUninitialized || daemonLocked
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
      : daemonLocked
        ? 'Vault locked'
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
                {avatarInitials(identity?.displayName ?? networkStatus?.displayName ?? 'P2P')}
              </div>
              <div style={{ minWidth: 0 }}>
                <div className="identity-name">
                  {identity?.displayName ??
                    (daemonUninitialized
                      ? 'New Node'
                      : daemonLocked
                        ? networkStatus?.displayName ?? 'Locked Node'
                        : 'Not Connected')}
                </div>
                <div className="peer-id-chip mono">
                  {identity?.handle ? `${identity.handle} • ` : ''}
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
                void refreshInviteInfo();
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

          <button
            type="button"
            className="btn-compact vault-btn"
            disabled={!daemonReady}
            onClick={() => {
              void refreshBlockedPeers();
              setShowVaultModal(true);
            }}
          >
            {vaultStatus?.passphraseProtected ? '🔒 Vault & Privacy' : 'Vault & Privacy'}
          </button>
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
                : daemonLocked
                  ? 'Unlock your vault to load encrypted conversations.'
                  : searchQuery.trim()
                    ? 'No contacts match your search.'
                    : 'No contacts yet. Click "+ Add Contact" to enter a @handle or invite code.'}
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
                        {thread.blocked && <span className="blocked-chip">Blocked</span>}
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
          if (daemonReady && selectedConversationId && !activePeerBlocked) {
            e.preventDefault();
            setDragActive(true);
          }
        }}
        onDragLeave={(e) => {
          if (!e.currentTarget.contains(e.relatedTarget as Node | null)) {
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
                    title="Inspect 60-digit safety number, block peer, or reset session"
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
                `Not connected to node-daemon at ${connStatus.profile.host}:${connStatus.profile.rpcPort}.`}{' '}
              (auto-retrying…)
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

        {activePeerUntrusted && activeThread?.peerId && (
          <div className="banner-error">
            <span>
              Security alert: {activeThread.title}&apos;s identity key changed. Outbound messages are
              held until you review & reset the session.
            </span>
            <button type="button" onClick={() => setShowSecurityModal(true)}>
              Review & Reset Session
            </button>
          </div>
        )}

        {activePeerBlocked && activeThread?.peerId && (
          <div className="banner-warning">
            <span>This peer is blocked. Incoming frames are dropped prior to decryption.</span>
            <button
              type="button"
              onClick={() => void handleToggleBlocked(activeThread.peerId!, false)}
            >
              Unblock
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

        <div className="messages-scroll" ref={messagesScrollRef}>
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
                const quoted = msg.replyToMessageId
                  ? activeMessageById.get(msg.replyToMessageId)
                  : undefined;

                return (
                  <React.Fragment key={msg.messageId}>
                    {showDayDivider && (
                      <div className="date-divider">
                        <span>{dayLabel}</span>
                      </div>
                    )}
                    <div
                      id={`msg-${msg.messageId}`}
                      className={`msg-row ${outgoing ? 'outgoing' : 'incoming'} ${
                        msg.state === 'FAILED' ? 'failed' : ''
                      }`}
                    >
                      <div className="msg-bubble">
                        {msg.replyToMessageId && (
                          <button
                            type="button"
                            className="reply-quote-box"
                            onClick={() => {
                              if (quoted) {
                                document
                                  .getElementById(`msg-${quoted.messageId}`)
                                  ?.scrollIntoView({ behavior: 'smooth', block: 'center' });
                              }
                            }}
                          >
                            <span className="reply-quote-author">
                              {quoted
                                ? quoted.senderPeerId === identity?.peerId
                                  ? 'You'
                                  : activeThread.title
                                : 'Quoted message'}
                            </span>
                            <span className="reply-quote-text">
                              {quoted ? quoted.content : 'Older message above'}
                            </span>
                          </button>
                        )}
                        <div>{msg.content}</div>
                      </div>
                      <div className="msg-meta">
                        <span>{formatTime(msg.hlcTimestamp)}</span>
                        <button
                          type="button"
                          className="reply-inline-btn"
                          onClick={() => {
                            setReplyingTo(msg);
                            composerRef.current?.focus();
                          }}
                        >
                          Reply
                        </button>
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
          onOpenFile={handleOpenFile}
          onShowInFolder={handleShowInFolder}
        />

        {replyingTo && (
          <div className="reply-composer-bar">
            <div className="reply-composer-content">
              <span className="reply-quote-author">
                Replying to{' '}
                {replyingTo.senderPeerId === identity?.peerId
                  ? 'yourself'
                  : activeThread?.title ?? shortPeerId(replyingTo.senderPeerId)}
              </span>
              <span className="reply-quote-text">{replyingTo.content}</span>
            </div>
            <button
              type="button"
              className="btn-compact"
              aria-label="Cancel reply"
              onClick={() => setReplyingTo(null)}
            >
              ✕
            </button>
          </div>
        )}

        <div className="composer">
          <button
            type="button"
            disabled={!daemonReady || !selectedConversationId || activePeerBlocked}
            onClick={() => void handleSendFile()}
            title="Attach & encrypt a file (or drag & drop)"
          >
            Attach File
          </button>
          <textarea
            ref={composerRef}
            rows={1}
            disabled={!daemonReady || !selectedConversationId || activePeerBlocked}
            value={composerText}
            onChange={(e) => setComposerText(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Escape' && replyingTo) {
                e.preventDefault();
                setReplyingTo(null);
              } else if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                void handleSendMessage();
              }
            }}
            placeholder={
              !daemonConnected
                ? 'Connect to daemon first…'
                : daemonUninitialized
                  ? 'Create your identity to begin…'
                  : daemonLocked
                    ? 'Unlock your vault to begin…'
                    : !selectedConversationId
                      ? 'Choose a conversation on the left…'
                      : activePeerBlocked
                        ? 'Unblock this peer to send messages…'
                        : 'Write an encrypted message (Enter to send, Shift+Enter for newline)…'
            }
          />
          <button
            type="button"
            className="primary"
            disabled={
              !daemonReady ||
              !selectedConversationId ||
              activePeerBlocked ||
              sendingMessage ||
              !composerText.trim()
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

      <VaultModal
        open={
          (daemonConnected && daemonLocked && !showConnectModal) ||
          (daemonReady && showVaultModal)
        }
        mode={daemonLocked ? 'unlock' : 'settings'}
        vaultStatus={vaultStatus}
        networkStatus={networkStatus}
        blockedPeers={blockedPeers}
        contacts={contacts}
        onUnlock={handleUnlockVault}
        onSetPassphrase={handleSetPassphrase}
        onUnblockPeer={(peerId) => handleToggleBlocked(peerId, false)}
        onOpenConnectSettings={() => setShowConnectModal(true)}
        onClose={() => setShowVaultModal(false)}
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
        onResolveHandle={handleResolveHandle}
        onAdd={handleAddContact}
      />

      <InviteModal
        open={showInviteModal}
        identity={identity}
        inviteInfo={inviteInfo}
        networkStatus={networkStatus}
        onRefreshInvite={refreshInviteInfo}
        onSaveHandle={handleSaveHandle}
        onClose={() => setShowInviteModal(false)}
        onCopy={(text) => window.p2pBridge.copyText(text)}
      />

      <SecurityModal
        open={showSecurityModal}
        peerId={activeThread?.peerId ?? null}
        peerTitle={activeThread?.title ?? 'Peer'}
        verified={activeThread?.verified ?? false}
        isBlocked={activePeerBlocked}
        hasIdentityMismatch={activePeerUntrusted}
        peerRouteStatus={activePeerStatus}
        onClose={() => setShowSecurityModal(false)}
        onFetchSafetyNumber={handleFetchSafetyNumber}
        onToggleVerified={handleToggleVerified}
        onResetSession={handleResetSession}
        onToggleBlocked={handleToggleBlocked}
        onCopy={(text) => window.p2pBridge.copyText(text)}
      />
    </div>
  );
}
