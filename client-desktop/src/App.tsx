import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  applyDeliveryStateUpdate,
  avatarHue,
  avatarInitials,
  directConversationId,
  formatBytes,
  friendlyFailureMessage,
  friendlyThreadTitle,
  hlcPhysicalMs,
  hydrateFileTransfers,
  isSameMessageGroup,
  mergeChatThreads,
  normalizeHistoryResponse,
  resolveDirectPeerId,
  upsertOrderedMessage
} from '../shared/chatLogic';
import type {
  BlockedPeerDto,
  ConnectionStatus,
  ContactAddResponseDto,
  ContactDto,
  ConversationDto,
  DaemonLifecycleState,
  DeliveryState,
  FileOfferDto,
  HandleResolveDto,
  IdentityDto,
  MessageDto,
  NetworkStatusDto,
  OutgoingTransferDto,
  PersistedFileTransferDto,
  ResetSessionResponseDto,
  SafetyNumberDto,
  SendFileResponseDto,
  SendMessageResponseDto,
  TransferState,
  VaultStatusDto
} from '../shared/types';
import { NewChatModal } from './components/NewChatModal';
import { OnboardingScreen } from './components/OnboardingScreen';
import { SafetyModal } from './components/SafetyModal';
import { SettingsModal } from './components/SettingsModal';
import { UnlockScreen } from './components/UnlockScreen';

const HISTORY_PAGE_SIZE = 50;
const SIDEBAR_PREVIEW_LIMIT = 25;

type TimelineItem =
  | { kind: 'message'; id: string; timestampMs: number; message: MessageDto }
  | { kind: 'incoming-file'; id: string; timestampMs: number; offer: FileOfferDto }
  | { kind: 'outgoing-file'; id: string; timestampMs: number; transfer: OutgoingTransferDto };

function isWindowFocused(): boolean {
  return document.visibilityState === 'visible' && document.hasFocus();
}

function formatClockTime(timestampMs: number | null): string {
  if (!timestampMs) {
    return '';
  }
  return new Date(timestampMs).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
}

function formatSidebarTime(timestampMs: number): string {
  if (!timestampMs) {
    return '';
  }
  const d = new Date(timestampMs);
  const now = new Date();
  const sameDay =
    d.getFullYear() === now.getFullYear() &&
    d.getMonth() === now.getMonth() &&
    d.getDate() === now.getDate();
  if (sameDay) {
    return d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  }
  const yesterday = new Date(now);
  yesterday.setDate(now.getDate() - 1);
  if (
    d.getFullYear() === yesterday.getFullYear() &&
    d.getMonth() === yesterday.getMonth() &&
    d.getDate() === yesterday.getDate()
  ) {
    return 'Yesterday';
  }
  return d.toLocaleDateString([], { month: 'short', day: 'numeric' });
}

function formatDayLabel(timestampMs: number | null): string | null {
  if (!timestampMs) {
    return null;
  }
  const d = new Date(timestampMs);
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
  return d.toLocaleDateString([], { month: 'long', day: 'numeric', year: 'numeric' });
}

function avatarStyle(seed: string): React.CSSProperties {
  const hue = avatarHue(seed);
  return {
    background: `linear-gradient(135deg, hsl(${hue}, 64%, 52%), hsl(${(hue + 28) % 360}, 66%, 40%))`
  };
}

function transferProgressPct(chunks: number, total: number, state: TransferState): number {
  if (state === 'COMPLETED') {
    return 100;
  }
  return total > 0 ? Math.min(100, Math.round((chunks / total) * 100)) : 0;
}

function renderTick(state: DeliveryState): string {
  switch (state) {
    case 'SENDING':
      return '…';
    case 'SENT':
      return '✓';
    case 'DELIVERED':
    case 'READ':
      return '✓✓';
    case 'FAILED':
      return '!';
  }
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function friendlyHandleError(err: unknown): string {
  const raw = err instanceof Error ? err.message : String(err);
  const lower = raw.toLowerCase();
  if (lower.includes('-32012') || lower.includes('already claimed') || lower.includes('taken')) {
    return 'That username is already taken — please pick another one.';
  }
  if (lower.includes('-32001') || lower.includes('unavailable') || lower.includes('timeout')) {
    return 'Could not reach the directory right now. Try again in a moment.';
  }
  return raw.replace(/\s*\(code -?\d+\)\s*$/, '').trim() || 'Could not save username.';
}

const VerifiedShieldIcon = () => (
  <svg width="14" height="14" viewBox="0 0 24 24" fill="none" aria-hidden="true">
    <path
      d="M12 3L5 6.1V11.6C5 16 8 20 12 21.2C16 20 19 16 19 11.6V6.1L12 3Z"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinejoin="round"
    />
    <path
      d="M9 12L11.2 14.2L15.4 9.9"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
    />
  </svg>
);

const GearIcon = () => (
  <svg width="16" height="16" viewBox="0 0 24 24" fill="none" aria-hidden="true">
    <circle cx="12" cy="12" r="3" stroke="currentColor" strokeWidth="1.9" />
    <path
      d="M19.4 15A1.65 1.65 0 0 0 19.73 16.82L19.79 16.88A2 2 0 1 1 16.96 19.71L16.9 19.65A1.65 1.65 0 0 0 15.08 19.32A1.65 1.65 0 0 0 14.08 20.83V21A2 2 0 1 1 10.08 21V20.91A1.65 1.65 0 0 0 9 19.4A1.65 1.65 0 0 0 7.18 19.73L7.12 19.79A2 2 0 1 1 4.29 16.96L4.35 16.9A1.65 1.65 0 0 0 4.68 15.08A1.65 1.65 0 0 0 3.17 14.08H3A2 2 0 1 1 3 10.08H3.09A1.65 1.65 0 0 0 4.6 9A1.65 1.65 0 0 0 4.27 7.18L4.21 7.12A2 2 0 1 1 7.04 4.29L7.1 4.35A1.65 1.65 0 0 0 8.92 4.68H9A1.65 1.65 0 0 0 10 3.17V3A2 2 0 1 1 14 3V3.09A1.65 1.65 0 0 0 15 4.6A1.65 1.65 0 0 0 16.82 4.27L16.88 4.21A2 2 0 1 1 19.71 7.04L19.65 7.1A1.65 1.65 0 0 0 19.32 8.92V9A1.65 1.65 0 0 0 20.83 10H21A2 2 0 1 1 21 14H20.91A1.65 1.65 0 0 0 19.4 15Z"
      stroke="currentColor"
      strokeWidth="1.6"
      strokeLinecap="round"
      strokeLinejoin="round"
    />
  </svg>
);

const FileIcon = () => (
  <svg width="20" height="20" viewBox="0 0 24 24" fill="none" aria-hidden="true">
    <path
      d="M14 3H7C5.9 3 5 3.9 5 5V19C5 20.1 5.9 21 7 21H17C18.1 21 19 20.1 19 19V8L14 3Z"
      stroke="currentColor"
      strokeWidth="1.8"
      strokeLinejoin="round"
    />
    <path d="M14 3V8H19" stroke="currentColor" strokeWidth="1.8" strokeLinejoin="round" />
  </svg>
);

const PaperclipIcon = () => (
  <svg width="18" height="18" viewBox="0 0 24 24" fill="none" aria-hidden="true">
    <path
      d="M20.5 11.4L12.1 19.8C10.1 21.8 6.9 21.8 4.9 19.8C2.9 17.8 2.9 14.6 4.9 12.6L13.3 4.2C14.6 2.9 16.8 2.9 18.1 4.2C19.4 5.5 19.4 7.7 18.1 9L9.8 17.3C9.1 18 8 18 7.3 17.3C6.6 16.6 6.6 15.5 7.3 14.8L14.5 7.6"
      stroke="currentColor"
      strokeWidth="1.85"
      strokeLinecap="round"
      strokeLinejoin="round"
    />
  </svg>
);

const SendIcon = () => (
  <svg width="17" height="17" viewBox="0 0 24 24" fill="none" aria-hidden="true">
    <path
      d="M21 3L10 14"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
    />
    <path
      d="M21 3L14.5 21L10 14L3 9.5L21 3Z"
      stroke="currentColor"
      strokeWidth="1.9"
      strokeLinejoin="round"
    />
  </svg>
);

const ReplyIcon = () => (
  <svg width="14" height="14" viewBox="0 0 24 24" fill="none" aria-hidden="true">
    <path
      d="M9 17L4 12L9 7"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
    />
    <path
      d="M20 18V15C20 13.3 18.7 12 17 12H4"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
    />
  </svg>
);

export default function App() {
  const [connStatus, setConnStatus] = useState<ConnectionStatus>({
    phase: 'connecting',
    profile: { host: '127.0.0.1', rpcPort: 9400, dataDir: '' },
    error: null
  });
  const [daemonState, setDaemonState] = useState<DaemonLifecycleState>('READY');
  const [vaultStatus, setVaultStatus] = useState<VaultStatusDto | null>(null);
  const [identity, setIdentity] = useState<IdentityDto | null>(null);
  const [networkStatus, setNetworkStatus] = useState<NetworkStatusDto | null>(null);
  const [contacts, setContacts] = useState<ContactDto[]>([]);
  const [conversations, setConversations] = useState<ConversationDto[]>([]);
  const [blockedPeers, setBlockedPeers] = useState<BlockedPeerDto[]>([]);
  const [untrustedPeers, setUntrustedPeers] = useState<Record<string, boolean>>({});
  const [unreadablePeers, setUnreadablePeers] = useState<string[]>([]);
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
  const [toastError, setToastError] = useState<string | null>(null);
  const [toastNotice, setToastNotice] = useState<string | null>(null);
  const [copiedOwnHandle, setCopiedOwnHandle] = useState(false);
  const [pendingHandleSetup, setPendingHandleSetup] = useState<{
    initialUsername: string;
    error: string | null;
  } | null>(null);

  const [editingTitle, setEditingTitle] = useState(false);
  const [titleDraft, setTitleDraft] = useState('');
  const [savingTitle, setSavingTitle] = useState(false);

  const [showNewChatModal, setShowNewChatModal] = useState(false);
  const [showSettingsModal, setShowSettingsModal] = useState(false);
  const [showSafetyModal, setShowSafetyModal] = useState(false);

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
  const lastTailItemIdRef = useRef<string | null>(null);
  const autoPromptedHandleRef = useRef(false);

  const daemonConnected = connStatus.phase === 'connected';
  const daemonUninitialized = daemonState === 'UNINITIALIZED';
  const daemonLocked = daemonState === 'LOCKED';
  const daemonReady = daemonConnected && daemonState === 'READY';

  const resetAllDaemonState = useCallback(() => {
    setDaemonState('READY');
    setVaultStatus(null);
    setIdentity(null);
    setNetworkStatus(null);
    setContacts([]);
    setConversations([]);
    setBlockedPeers([]);
    setUntrustedPeers({});
    setUnreadablePeers([]);
    setSelectedConversationId(null);
    setMessagesByConv({});
    setNextBeforeByConv({});
    setUnreadCounts({});
    setIncomingOffers([]);
    setOutgoingTransfers([]);
    setReplyingTo(null);
    setToastError(null);
    setToastNotice(null);
    setEditingTitle(false);
    setShowSettingsModal(false);
    setShowSafetyModal(false);
    setShowNewChatModal(false);
    setPendingHandleSetup(null);
    autoPromptedHandleRef.current = false;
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

  const threadsByConvId = useMemo(() => {
    const map = new Map<string, (typeof threads)[number]>();
    for (const t of threads) {
      map.set(t.conversationId, t);
    }
    return map;
  }, [threads]);

  const filteredThreads = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q) {
      return threads;
    }
    return threads.filter((t) => {
      const display = friendlyThreadTitle(t.title, t.handle).toLowerCase();
      return (
        display.includes(q) ||
        (t.handle && t.handle.toLowerCase().includes(q)) ||
        (t.lastMessagePreview && t.lastMessagePreview.toLowerCase().includes(q))
      );
    });
  }, [threads, searchQuery]);

  const activeThread = useMemo(
    () => (selectedConversationId ? threadsByConvId.get(selectedConversationId) ?? null : null),
    [threadsByConvId, selectedConversationId]
  );

  const activeTitle = activeThread
    ? friendlyThreadTitle(activeThread.title, activeThread.handle)
    : '';
  const activePeerBlocked = Boolean(activeThread?.peerId && blockedPeerIds.has(activeThread.peerId));
  const activePeerUntrusted = Boolean(activeThread?.peerId && untrustedPeers[activeThread.peerId]);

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

  const otherChatPendingOffer = useMemo(
    () =>
      incomingOffers.find(
        (offer) => offer.state === 'OFFERED' && offer.conversationId !== selectedConversationId
      ) ?? null,
    [incomingOffers, selectedConversationId]
  );

  const timelineItems = useMemo<TimelineItem[]>(() => {
    if (!selectedConversationId) {
      return [];
    }
    const items: TimelineItem[] = [];
    for (const msg of activeMessages) {
      items.push({
        kind: 'message',
        id: `m-${msg.messageId}`,
        timestampMs: hlcPhysicalMs(msg.hlcTimestamp) ?? msg.createdAt ?? 0,
        message: msg
      });
    }
    for (const offer of incomingOffers) {
      if (offer.conversationId === selectedConversationId) {
        items.push({
          kind: 'incoming-file',
          id: `in-${offer.transferId}`,
          timestampMs: offer.receivedAt || 0,
          offer
        });
      }
    }
    for (const tx of outgoingTransfers) {
      if (tx.conversationId === selectedConversationId) {
        items.push({
          kind: 'outgoing-file',
          id: `out-${tx.transferId}`,
          timestampMs: tx.startedAt || 0,
          transfer: tx
        });
      }
    }
    items.sort((a, b) => a.timestampMs - b.timestampMs);
    return items;
  }, [activeMessages, incomingOffers, outgoingTransfers, selectedConversationId]);

  const refreshSidebar = useCallback(async () => {
    const [contactList, conversationList] = await Promise.all([
      window.p2pBridge.callRpc<ContactDto[]>('contacts.list'),
      window.p2pBridge.callRpc<ConversationDto[]>('conversations.list')
    ]);
    setContacts(contactList);
    setConversations(conversationList);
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
      // Best-effort read receipt
    }
  }, []);

  const loadConversationHistory = useCallback(
    async (conversationId: string, before?: string | null) => {
      const params: Record<string, unknown> = { conversationId, limit: HISTORY_PAGE_SIZE };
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
      if (
        ownPeer &&
        page.messages.some(
          (m) => m.senderPeerId === ownPeer && m.failureReason === 'UNTRUSTED_IDENTITY'
        )
      ) {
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
    setToastError(null);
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
      const [id, vs, contactList, conversationList, blockedList, persistedFiles] =
        await Promise.all([
          window.p2pBridge.callRpc<IdentityDto>('identity.get'),
          window.p2pBridge.callRpc<VaultStatusDto>('vault.status'),
          window.p2pBridge.callRpc<ContactDto[]>('contacts.list'),
          window.p2pBridge.callRpc<ConversationDto[]>('conversations.list'),
          window.p2pBridge.callRpc<BlockedPeerDto[]>('contacts.blockedList'),
          window.p2pBridge.callRpc<PersistedFileTransferDto[]>('files.list')
        ]);
      setIdentity(id);
      if (!id.handle && !autoPromptedHandleRef.current) {
        autoPromptedHandleRef.current = true;
        setPendingHandleSetup((prev) => prev ?? { initialUsername: '', error: null });
      }
      setVaultStatus(vs);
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
            if (res.status !== 'fulfilled' || res.value.page.messages.length === 0) {
              continue;
            }
            let merged = next[res.value.conversationId] ?? [];
            for (const msg of res.value.page.messages) {
              merged = upsertOrderedMessage(merged, msg);
            }
            next[res.value.conversationId] = merged;
            changed = true;
          }
          return changed ? next : prev;
        });
      }
    } catch (err) {
      setToastError(err instanceof Error ? err.message : String(err));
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

        case 'message.unreadable': {
          const { peerId } = evt.payload;
          if (peerId) {
            setUnreadablePeers((prev) => (prev.includes(peerId) ? prev : [...prev, peerId]));
          }
          break;
        }

        case 'security.identityChanged': {
          const { peerId } = evt.payload;
          if (peerId) {
            setUntrustedPeers((prev) => ({ ...prev, [peerId]: true }));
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
              ...prev,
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
              }
            ];
          });
          void refreshSidebar();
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
  }, [bootstrapConnectedDaemon, markConversationReadQuietly, refreshSidebar, resetAllDaemonState]);

  useEffect(() => {
    if (!toastNotice) {
      return;
    }
    const timer = setTimeout(() => setToastNotice(null), 3200);
    return () => clearTimeout(timer);
  }, [toastNotice]);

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
    setEditingTitle(false);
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
      setToastError(err instanceof Error ? err.message : String(err));
    });
  }, [selectedConversationId, daemonReady, loadConversationHistory]);

  useLayoutEffect(() => {
    const scrollEl = messagesScrollRef.current;
    const saved = scrollRestoreRef.current;
    const tailId = timelineItems.length > 0 ? timelineItems[timelineItems.length - 1].id : null;
    const switchedConv = selectedConversationId !== lastRenderedConvRef.current;

    if (saved && scrollEl && !switchedConv) {
      scrollEl.scrollTop = scrollEl.scrollHeight - saved.scrollHeight + saved.scrollTop;
      scrollRestoreRef.current = null;
    } else if (switchedConv || (tailId && tailId !== lastTailItemIdRef.current)) {
      messagesEndRef.current?.scrollIntoView({ behavior: switchedConv ? 'auto' : 'smooth' });
    }

    lastRenderedConvRef.current = selectedConversationId;
    lastTailItemIdRef.current = tailId;
  }, [timelineItems, selectedConversationId]);

  const waitForRelayReady = async () => {
    for (let i = 0; i < 10; i++) {
      try {
        const status = await window.p2pBridge.callRpc<NetworkStatusDto>('network.status');
        if (status.relayConnected) {
          return;
        }
      } catch {
        // Keep waiting up to 2.5s
      }
      await sleep(250);
    }
  };

  const claimHandleWithRetry = async (username: string) => {
    const retryDelays = [900, 1500];
    let lastErr: unknown;
    for (let attempt = 0; attempt <= retryDelays.length; attempt++) {
      try {
        return await window.p2pBridge.callRpc<IdentityDto>('identity.setHandle', {
          handle: username
        });
      } catch (err) {
        lastErr = err;
        const msg = err instanceof Error ? err.message.toLowerCase() : String(err).toLowerCase();
        const transient =
          msg.includes('-32001') ||
          msg.includes('unavailable') ||
          msg.includes('no active relay') ||
          msg.includes('could not reach');
        if (!transient || attempt === retryDelays.length) {
          throw err;
        }
        await sleep(retryDelays[attempt]);
      }
    }
    throw lastErr;
  };

  const handleCreateAccount = async (displayName: string, username: string, passphrase: string) => {
    autoPromptedHandleRef.current = true;
    await window.p2pBridge.callRpc<IdentityDto>('identity.create', { displayName, passphrase });
    await waitForRelayReady();
    try {
      await claimHandleWithRetry(username);
      setPendingHandleSetup(null);
      await bootstrapConnectedDaemon();
      setToastNotice(`Welcome, ${displayName}! Friends can add you as @${username}.`);
    } catch (err) {
      await bootstrapConnectedDaemon();
      setPendingHandleSetup({
        initialUsername: username,
        error: friendlyHandleError(err)
      });
    }
  };

  const handleClaimHandleOnly = async (username: string) => {
    try {
      const updated = await claimHandleWithRetry(username);
      setIdentity(updated);
      setPendingHandleSetup(null);
      setToastNotice(`You're all set as @${username}.`);
    } catch (err) {
      throw new Error(friendlyHandleError(err));
    }
  };

  const handleUnlockVault = async (passphrase: string) => {
    await window.p2pBridge.callRpc<VaultStatusDto>('vault.unlock', { passphrase });
    await bootstrapConnectedDaemon();
  };

  const handleSaveHandle = async (handle: string) => {
    try {
      const updated = await claimHandleWithRetry(handle);
      setIdentity(updated);
    } catch (err) {
      throw new Error(friendlyHandleError(err));
    }
  };

  const handleSetPassphrase = async (currentPassphrase: string | null, newPassphrase: string) => {
    const params: Record<string, unknown> = { newPassphrase };
    if (currentPassphrase !== null) {
      params.currentPassphrase = currentPassphrase;
    }
    const updated = await window.p2pBridge.callRpc<VaultStatusDto>('vault.setPassphrase', params);
    setVaultStatus(updated);
  };

  const handleResolveHandle = useCallback((handle: string) => {
    return window.p2pBridge.callRpc<HandleResolveDto>('contacts.resolveHandle', { handle });
  }, []);

  const handleStartChat = async (handleOrInput: string, refreshExisting: boolean) => {
    const res = await window.p2pBridge.callRpc<ContactAddResponseDto>('contacts.add', {
      inviteCode: handleOrInput,
      refresh: refreshExisting
    });
    await refreshSidebar();
    const targetConvId =
      res.conversationId ?? (identity ? directConversationId(identity.peerId, res.peerId) : null);
    if (targetConvId) {
      setSelectedConversationId(targetConvId);
    }
  };

  const handleSaveRename = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!activeThread?.peerId) {
      return;
    }
    const clean = titleDraft.trim();
    if (!clean) {
      setEditingTitle(false);
      return;
    }
    setSavingTitle(true);
    try {
      await window.p2pBridge.callRpc('contacts.rename', {
        peerId: activeThread.peerId,
        displayName: clean
      });
      await refreshSidebar();
      setEditingTitle(false);
      setToastNotice(`Renamed to ${clean}`);
    } catch (err) {
      setToastError(err instanceof Error ? err.message : 'Could not rename contact.');
    } finally {
      setSavingTitle(false);
    }
  };

  const handleCopyOwnHandle = async () => {
    if (!identity?.handle) {
      return;
    }
    await window.p2pBridge.copyText(identity.handle);
    setCopiedOwnHandle(true);
    setTimeout(() => setCopiedOwnHandle(false), 1500);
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
    setToastError(null);
    setSendingMessage(true);
    setComposerText('');
    setReplyingTo(null);
    if (composerRef.current) {
      composerRef.current.style.height = 'auto';
    }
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
      await Promise.all([loadConversationHistory(selectedConversationId), refreshSidebar()]);
    } catch (err) {
      setComposerText(text);
      setReplyingTo(replyTarget);
      setToastError(err instanceof Error ? err.message : 'Could not send message.');
    } finally {
      setSendingMessage(false);
    }
  };

  const handleRetryMessage = async (messageId: string) => {
    setRetryingIds((prev) => ({ ...prev, [messageId]: true }));
    setToastError(null);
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
      setToastError(err instanceof Error ? err.message : 'Could not retry message.');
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
      setToastError(err instanceof Error ? err.message : 'Could not load older messages.');
    } finally {
      setLoadingOlderConv(null);
    }
  };

  const dispatchFileSend = async (filePath: string, fileName: string) => {
    if (!selectedConversationId || !daemonReady || activePeerBlocked) {
      return;
    }
    setToastError(null);
    try {
      const res = await window.p2pBridge.callRpc<SendFileResponseDto>('files.send', {
        conversationId: selectedConversationId,
        filePath
      });
      setOutgoingTransfers((prev) => [
        ...prev,
        {
          transferId: res.transferId,
          conversationId: selectedConversationId,
          fileName,
          filePath,
          chunksReceived: 0,
          totalChunks: 0,
          // The daemon reports here when the offer could not be sent at all.
          state: res.failureReason ? 'FAILED' : 'OFFERED',
          startedAt: Date.now(),
          failureReason: res.failureReason
        }
      ]);
      void refreshFileTransfers();
    } catch (err) {
      setToastError(err instanceof Error ? err.message : 'Could not send file.');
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
    for (const file of Array.from(e.dataTransfer.files)) {
      const localPath = window.p2pBridge.getDroppedFilePath(file);
      if (localPath) {
        await dispatchFileSend(localPath, file.name || localPath);
      } else {
        setToastError('Could not attach that file — use the paperclip button instead.');
      }
    }
  };

  const handleAcceptFileOffer = async (offer: FileOfferDto) => {
    const dest = await window.p2pBridge.pickSaveDestination(offer.fileName);
    if (dest.canceled || !dest.filePath) {
      return;
    }
    setToastError(null);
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
        setToastError('This file offer expired. Ask the sender to share it again.');
      }
    } catch (err) {
      setToastError(err instanceof Error ? err.message : 'Could not accept file.');
    }
  };

  const handleCancelTransfer = async (transferId: string) => {
    try {
      await window.p2pBridge.callRpc('files.cancel', { transferId });
      setIncomingOffers((prev) =>
        prev.map((item) => (item.transferId === transferId ? { ...item, state: 'CANCELLED' } : item))
      );
      setOutgoingTransfers((prev) =>
        prev.map((item) => (item.transferId === transferId ? { ...item, state: 'CANCELLED' } : item))
      );
    } catch (err) {
      setToastError(err instanceof Error ? err.message : 'Could not cancel transfer.');
    }
  };

  const handleOpenFile = async (filePath: string) => {
    const err = await window.p2pBridge.openPath(filePath);
    if (err) {
      setToastError(`Could not open file: ${err}`);
    }
  };

  const handleShowInFolder = async (filePath: string) => {
    await window.p2pBridge.showItemInFolder(filePath);
  };

  const handleFetchSafetyNumber = useCallback((peerId: string) => {
    return window.p2pBridge.callRpc<SafetyNumberDto>('contacts.safetyNumber', { peerId });
  }, []);

  const handleAcceptContact = useCallback(
    async (peerId: string) => {
      try {
        await window.p2pBridge.callRpc<ContactDto>('contacts.accept', { peerId });
        await refreshSidebar();
      } catch (err) {
        setToastError(err instanceof Error ? err.message : 'Could not accept this contact');
      }
    },
    [refreshSidebar]
  );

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
      setToastError(null);
      await refreshSidebar();
      return res;
    },
    [refreshSidebar]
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

  // ---------------- Top-level Screens ----------------

  if (!daemonConnected) {
    const failed = connStatus.phase === 'error';
    return (
      <div className="auth-stage">
        <div className="auth-card auth-card-compact splash-card">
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
          {failed ? (
            <>
              <div className="auth-heading">
                <h1>Couldn&apos;t start background service</h1>
                <p>{connStatus.error || 'Please try again in a moment.'}</p>
              </div>
              <button
                type="button"
                className="btn-primary btn-block btn-lg"
                onClick={() => void window.p2pBridge.connect(connStatus.profile)}
              >
                Try Again
              </button>
            </>
          ) : (
            <>
              <div className="splash-spinner" aria-hidden="true" />
              <div className="auth-heading">
                <h1>Starting P2P Chat…</h1>
                <p>Preparing your private messaging workspace.</p>
              </div>
            </>
          )}
        </div>
      </div>
    );
  }

  if (daemonUninitialized || pendingHandleSetup) {
    return (
      <OnboardingScreen
        mode={daemonUninitialized ? 'create' : 'claim-handle'}
        existingDisplayName={identity?.displayName ?? null}
        initialUsername={pendingHandleSetup?.initialUsername}
        initialError={pendingHandleSetup?.error ?? null}
        onCreateAccount={handleCreateAccount}
        onClaimHandleOnly={handleClaimHandleOnly}
        onSkipHandle={() => setPendingHandleSetup(null)}
      />
    );
  }

  if (daemonLocked) {
    return (
      <UnlockScreen
        displayName={networkStatus?.displayName ?? null}
        onUnlock={handleUnlockVault}
      />
    );
  }

  const onlineDotClass = networkStatus?.relayConnected ? 'online' : 'connecting';
  const hasMoreHistory = Boolean(selectedConversationId && nextBeforeByConv[selectedConversationId]);
  const pendingOfferThread = otherChatPendingOffer
    ? threadsByConvId.get(otherChatPendingOffer.conversationId)
    : undefined;
  const pendingOfferSender = pendingOfferThread
    ? friendlyThreadTitle(pendingOfferThread.title, pendingOfferThread.handle)
    : 'Someone';

  return (
    <div className="app-shell">
      <aside className="sidebar">
        <div className="sidebar-header">
          <h1 className="sidebar-title">Chats</h1>
          <button
            type="button"
            className="btn-primary btn-sm sidebar-new-btn"
            onClick={() => setShowNewChatModal(true)}
            title="Start a new chat"
          >
            + New Chat
          </button>
        </div>

        <div className="sidebar-search">
          <input
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="Search chats…"
            aria-label="Search chats"
          />
        </div>

        <div className="thread-list">
          {filteredThreads.length === 0 ? (
            <div className="sidebar-empty">
              {searchQuery.trim()
                ? 'No matching chats.'
                : 'No chats yet. Click "+ New Chat" to find a friend by their @username.'}
            </div>
          ) : (
            filteredThreads.map((thread) => {
              const display = friendlyThreadTitle(thread.title, thread.handle);
              const unread = unreadCounts[thread.conversationId] ?? 0;
              const isSelected = selectedConversationId === thread.conversationId;
              const previewText = thread.lastMessagePreview || thread.handle || 'No messages yet';

              return (
                <button
                  key={thread.conversationId}
                  type="button"
                  className={`thread-item ${isSelected ? 'active' : ''}`}
                  onClick={() => setSelectedConversationId(thread.conversationId)}
                >
                  <div className="avatar md" style={avatarStyle(thread.peerId ?? thread.conversationId)}>
                    {avatarInitials(display)}
                  </div>
                  <div className="thread-content">
                    <div className="thread-top-row">
                      <div className="thread-name-group">
                        <span className="thread-name">{display}</span>
                        {thread.verified && (
                          <span className="verified-icon" title="Verified">
                            <VerifiedShieldIcon />
                          </span>
                        )}
                        {thread.blocked && <span className="pill-blocked">Blocked</span>}
                        {thread.isNew && !thread.blocked && <span className="status-badge warn">New contact</span>}
                      </div>
                      <span className="thread-time">{formatSidebarTime(thread.sortKeyMs)}</span>
                    </div>
                    <div className="thread-bottom-row">
                      <span className="thread-preview">{previewText}</span>
                      {unread > 0 && <span className="unread-badge">{unread}</span>}
                    </div>
                  </div>
                </button>
              );
            })
          )}
        </div>

        <div className="user-dock">
          <div className="user-dock-left">
            <div className="avatar-presence">
              <div className="avatar sm" style={avatarStyle(identity?.displayName ?? 'Me')}>
                {avatarInitials(identity?.displayName ?? 'Me')}
              </div>
              <span
                className={`presence-dot ${onlineDotClass}`}
                title={networkStatus?.relayConnected ? 'Online' : 'Connecting…'}
              />
            </div>
            <div className="user-dock-meta">
              <div className="user-dock-name">{identity?.displayName ?? 'Account'}</div>
              <button
                type="button"
                className="user-dock-handle"
                onClick={() => {
                  if (identity?.handle) {
                    void handleCopyOwnHandle();
                  } else {
                    setShowSettingsModal(true);
                  }
                }}
                title={identity?.handle ? 'Click to copy your @username' : 'Claim a username'}
              >
                {copiedOwnHandle ? 'Copied!' : identity?.handle || 'Set @username'}
              </button>
            </div>
          </div>
          <button
            type="button"
            className="icon-btn"
            aria-label="Settings"
            title="Settings"
            onClick={() => {
              void refreshBlockedPeers();
              setShowSettingsModal(true);
            }}
          >
            <GearIcon />
          </button>
        </div>
      </aside>

      <main
        className="chat-pane"
        onDragOver={(e) => {
          if (selectedConversationId && !activePeerBlocked) {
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
            <FileIcon />
            <div>Drop file to send to {activeTitle}</div>
          </div>
        )}

        {activeThread ? (
          <header className="chat-header">
            <div className="chat-header-left">
              <div className="avatar sm" style={avatarStyle(activeThread.peerId ?? activeThread.conversationId)}>
                {avatarInitials(activeTitle)}
              </div>
              <div className="chat-header-meta">
                {editingTitle ? (
                  <form className="rename-inline-form" onSubmit={handleSaveRename}>
                    <input
                      value={titleDraft}
                      disabled={savingTitle}
                      maxLength={64}
                      onChange={(e) => setTitleDraft(e.target.value)}
                      onBlur={() => setEditingTitle(false)}
                      onKeyDown={(e) => {
                        if (e.key === 'Escape') {
                          setEditingTitle(false);
                        }
                      }}
                      autoFocus
                    />
                  </form>
                ) : (
                  <div className="chat-header-title-row">
                    <span className="chat-header-title">{activeTitle}</span>
                    {activeThread.peerId && (
                      <button
                        type="button"
                        className="inline-pencil-btn"
                        aria-label="Rename contact"
                        title="Rename contact"
                        onClick={() => {
                          setTitleDraft(activeTitle === 'New Contact' ? '' : activeTitle);
                          setEditingTitle(true);
                        }}
                      >
                        ✎
                      </button>
                    )}
                  </div>
                )}
                <div className="chat-header-sub">
                  {activeThread.handle || 'End-to-end encrypted'}
                </div>
              </div>
            </div>

            {activeThread.peerId && (
              <button
                type="button"
                className={`safety-pill ${activeThread.verified ? 'verified' : ''}`}
                onClick={() => setShowSafetyModal(true)}
                title="View safety code & privacy options"
              >
                <VerifiedShieldIcon />
                <span>{activeThread.verified ? 'Verified' : 'Safety Code'}</span>
              </button>
            )}
          </header>
        ) : (
          <header className="chat-header chat-header-idle">
            <span className="chat-header-title">P2P Chat</span>
          </header>
        )}

        {otherChatPendingOffer && (
          <div className="banner-bar info">
            <span>
              {pendingOfferSender} wants to send you <strong>{otherChatPendingOffer.fileName}</strong> (
              {formatBytes(otherChatPendingOffer.fileSize)})
            </span>
            <button
              type="button"
              className="btn-secondary btn-sm"
              onClick={() => setSelectedConversationId(otherChatPendingOffer.conversationId)}
            >
              View
            </button>
          </div>
        )}

        {unreadablePeers.map((peerId) => (
          <div className="banner-bar warn" key={peerId}>
            <span>
              A message from{' '}
              {contacts.find((c) => c.peerId === peerId)?.displayName || `${peerId.slice(0, 12)}…`}{' '}
              couldn’t be read. The app is trying to get it sent again.
            </span>
            <button
              type="button"
              className="btn-secondary btn-sm"
              onClick={() => setUnreadablePeers((prev) => prev.filter((id) => id !== peerId))}
            >
              Dismiss
            </button>
          </div>
        ))}

        {activePeerUntrusted && activeThread?.peerId && (
          <div className="banner-bar danger">
            <span>
              {activeTitle}&apos;s safety code changed. Messages are paused until you review it.
            </span>
            <button
              type="button"
              className="btn-secondary btn-sm"
              onClick={() => setShowSafetyModal(true)}
            >
              Review
            </button>
          </div>
        )}

        {activeThread?.isNew && activeThread.peerId && !activePeerBlocked && (
          <div className="banner-bar warn">
            <span>
              You haven’t added {activeTitle}. A name alone doesn’t prove who this is.
            </span>
            <button
              type="button"
              className="btn-secondary btn-sm"
              onClick={() => void handleAcceptContact(activeThread.peerId!)}
            >
              Accept
            </button>
            <button
              type="button"
              className="btn-secondary btn-sm"
              onClick={() => void handleToggleBlocked(activeThread.peerId!, true)}
            >
              Block
            </button>
          </div>
        )}

        {activePeerBlocked && activeThread?.peerId && (
          <div className="banner-bar warn">
            <span>You blocked {activeTitle}.</span>
            <button
              type="button"
              className="btn-secondary btn-sm"
              onClick={() => void handleToggleBlocked(activeThread.peerId!, false)}
            >
              Unblock
            </button>
          </div>
        )}

        {toastError && (
          <div className="banner-bar danger">
            <span>{toastError}</span>
            <button type="button" className="btn-ghost btn-sm" onClick={() => setToastError(null)}>
              Dismiss
            </button>
          </div>
        )}

        {toastNotice && (
          <div className="banner-bar success">
            <span>{toastNotice}</span>
            <button type="button" className="btn-ghost btn-sm" onClick={() => setToastNotice(null)}>
              Dismiss
            </button>
          </div>
        )}

        <div className="timeline-scroll" ref={messagesScrollRef}>
          {!activeThread ? (
            <div className="welcome-empty">
              <div className="welcome-icon" aria-hidden="true">
                <VerifiedShieldIcon />
              </div>
              <h2>Private, encrypted messaging</h2>
              <p>
                {threads.length === 0
                  ? 'Find a friend by their @username to start your first conversation.'
                  : 'Select a conversation on the left, or start a new chat.'}
              </p>
              <button
                type="button"
                className="btn-primary btn-lg"
                onClick={() => setShowNewChatModal(true)}
              >
                + New Chat
              </button>
            </div>
          ) : timelineItems.length === 0 ? (
            <div className="welcome-empty">
              <div className="avatar lg" style={avatarStyle(activeThread.peerId ?? activeThread.conversationId)}>
                {avatarInitials(activeTitle)}
              </div>
              <h2>Say hello to {activeTitle}</h2>
              <p>
                Messages and files you share here are private and end-to-end encrypted. Drag a file
                into this window anytime to share it.
              </p>
            </div>
          ) : (
            <>
              {hasMoreHistory && (
                <div className="load-older-wrap">
                  <button
                    type="button"
                    className="btn-secondary btn-sm"
                    disabled={loadingOlderConv === selectedConversationId}
                    onClick={() => void handleLoadOlder()}
                  >
                    {loadingOlderConv === selectedConversationId ? 'Loading…' : 'Load older messages'}
                  </button>
                </div>
              )}

              {timelineItems.map((item, idx) => {
                const dayLabel = formatDayLabel(item.timestampMs);
                const prevDayLabel = idx > 0 ? formatDayLabel(timelineItems[idx - 1].timestampMs) : null;
                const showDayDivider = Boolean(dayLabel && dayLabel !== prevDayLabel);

                if (item.kind === 'message') {
                  const msg = item.message;
                  const outgoing = identity ? msg.senderPeerId === identity.peerId : false;
                  const prevItem = idx > 0 ? timelineItems[idx - 1] : undefined;
                  const grouped =
                    !showDayDivider &&
                    prevItem?.kind === 'message' &&
                    isSameMessageGroup(prevItem.message, msg);
                  const quoted = msg.replyToMessageId
                    ? activeMessageById.get(msg.replyToMessageId)
                    : undefined;

                  return (
                    <React.Fragment key={item.id}>
                      {showDayDivider && (
                        <div className="day-divider">
                          <span>{dayLabel}</span>
                        </div>
                      )}
                      <div
                        id={`msg-${msg.messageId}`}
                        className={`msg-row ${outgoing ? 'out' : 'in'} ${grouped ? 'grouped' : ''} ${
                          msg.state === 'FAILED' ? 'failed' : ''
                        }`}
                      >
                        <div className="msg-bubble-wrap">
                          <button
                            type="button"
                            className="msg-hover-reply"
                            aria-label="Reply"
                            title="Reply"
                            onClick={() => {
                              setReplyingTo(msg);
                              composerRef.current?.focus();
                            }}
                          >
                            <ReplyIcon />
                          </button>

                          <div className="msg-bubble">
                            {msg.replyToMessageId && (
                              <button
                                type="button"
                                className="reply-quote"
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
                                      : activeTitle
                                    : 'Earlier message'}
                                </span>
                                <span className="reply-quote-text">
                                  {quoted ? quoted.content : 'Scroll up to view'}
                                </span>
                              </button>
                            )}
                            <span className="msg-text">{msg.content}</span>
                            <span className="msg-inline-meta">
                              <span className="msg-time">{formatClockTime(item.timestampMs)}</span>
                              {outgoing && (
                                <span className={`msg-tick ${msg.state}`}>
                                  {renderTick(msg.state)}
                                </span>
                              )}
                            </span>
                          </div>
                        </div>

                        {outgoing && msg.state === 'FAILED' && (
                          <div className="msg-failure-row">
                            <span>{friendlyFailureMessage(msg.failureReason)}</span>
                            <button
                              type="button"
                              className="retry-link"
                              disabled={Boolean(retryingIds[msg.messageId])}
                              onClick={() => void handleRetryMessage(msg.messageId)}
                            >
                              {retryingIds[msg.messageId] ? 'Retrying…' : 'Retry'}
                            </button>
                          </div>
                        )}
                      </div>
                    </React.Fragment>
                  );
                }

                if (item.kind === 'incoming-file') {
                  const offer = item.offer;
                  const pct = transferProgressPct(offer.chunksReceived, offer.totalChunks, offer.state);
                  const active =
                    offer.state === 'ACCEPTED' || offer.state === 'IN_PROGRESS' || offer.state === 'PAUSED';
                  const statusText =
                    offer.state === 'OFFERED'
                      ? 'Incoming file'
                      : offer.state === 'COMPLETED'
                        ? 'Saved'
                        : offer.state === 'CANCELLED'
                          ? 'Declined'
                          : offer.state === 'FAILED'
                            ? 'Transfer failed'
                            : offer.state === 'PAUSED'
                              ? `Waiting for sender… ${pct}%`
                              : `Downloading… ${pct}%`;

                  return (
                    <React.Fragment key={item.id}>
                      {showDayDivider && (
                        <div className="day-divider">
                          <span>{dayLabel}</span>
                        </div>
                      )}
                      <div className="msg-row in">
                        <div className="file-card">
                          <div className="file-card-top">
                            <div className="file-card-icon">
                              <FileIcon />
                            </div>
                            <div className="file-card-info">
                              <div className="file-card-name" title={offer.fileName}>
                                {offer.fileName}
                              </div>
                              <div className="file-card-sub">
                                {formatBytes(offer.fileSize)} · {statusText}
                              </div>
                            </div>
                          </div>

                          {active && (
                            <div className="file-progress">
                              <div className="file-progress-fill" style={{ width: `${pct}%` }} />
                            </div>
                          )}

                          <div className="file-card-actions">
                            {offer.state === 'OFFERED' && (
                              <>
                                <button
                                  type="button"
                                  className="btn-primary btn-sm"
                                  onClick={() => void handleAcceptFileOffer(offer)}
                                >
                                  Save As…
                                </button>
                                <button
                                  type="button"
                                  className="btn-danger-ghost btn-sm"
                                  onClick={() => void handleCancelTransfer(offer.transferId)}
                                >
                                  Decline
                                </button>
                              </>
                            )}
                            {active && (
                              <button
                                type="button"
                                className="btn-danger-ghost btn-sm"
                                onClick={() => void handleCancelTransfer(offer.transferId)}
                              >
                                Cancel
                              </button>
                            )}
                            {offer.state === 'COMPLETED' && offer.savePath && (
                              <>
                                <button
                                  type="button"
                                  className="btn-secondary btn-sm"
                                  onClick={() => void handleOpenFile(offer.savePath!)}
                                >
                                  Open
                                </button>
                                <button
                                  type="button"
                                  className="btn-ghost btn-sm"
                                  onClick={() => void handleShowInFolder(offer.savePath!)}
                                >
                                  Show in Folder
                                </button>
                              </>
                            )}
                          </div>
                        </div>
                      </div>
                    </React.Fragment>
                  );
                }

                const tx = item.transfer;
                const pct = transferProgressPct(tx.chunksReceived, tx.totalChunks, tx.state);
                const active = tx.state === 'ACCEPTED' || tx.state === 'IN_PROGRESS';
                const statusText = tx.failureReason
                  ? 'Could not deliver offer'
                  : tx.state === 'OFFERED'
                    ? 'Waiting for recipient…'
                    : tx.state === 'COMPLETED'
                      ? 'Sent'
                      : tx.state === 'CANCELLED'
                        ? 'Cancelled'
                        : tx.state === 'FAILED'
                          ? 'Failed'
                          : `Sending… ${pct}%`;

                return (
                  <React.Fragment key={item.id}>
                    {showDayDivider && (
                      <div className="day-divider">
                        <span>{dayLabel}</span>
                      </div>
                    )}
                    <div className="msg-row out">
                      <div className="file-card file-card-out">
                        <div className="file-card-top">
                          <div className="file-card-icon">
                            <FileIcon />
                          </div>
                          <div className="file-card-info">
                            <div className="file-card-name" title={tx.fileName}>
                              {tx.fileName}
                            </div>
                            <div className="file-card-sub">
                              {tx.fileSize !== undefined ? `${formatBytes(tx.fileSize)} · ` : ''}
                              {statusText}
                            </div>
                          </div>
                        </div>

                        {active && (
                          <div className="file-progress">
                            <div className="file-progress-fill" style={{ width: `${pct}%` }} />
                          </div>
                        )}

                        <div className="file-card-actions">
                          {tx.filePath && (
                            <button
                              type="button"
                              className="btn-ghost btn-sm"
                              onClick={() => void handleShowInFolder(tx.filePath)}
                            >
                              Show in Folder
                            </button>
                          )}
                          {(tx.state === 'OFFERED' || active) && (
                            <button
                              type="button"
                              className="btn-danger-ghost btn-sm"
                              onClick={() => void handleCancelTransfer(tx.transferId)}
                            >
                              Cancel
                            </button>
                          )}
                        </div>
                      </div>
                    </div>
                  </React.Fragment>
                );
              })}
            </>
          )}
          <div ref={messagesEndRef} />
        </div>

        {activeThread && (
          <div className="composer-shell">
            {replyingTo && (
              <div className="reply-bar">
                <div className="reply-bar-content">
                  <span className="reply-quote-author">
                    Replying to{' '}
                    {replyingTo.senderPeerId === identity?.peerId ? 'yourself' : activeTitle}
                  </span>
                  <span className="reply-quote-text">{replyingTo.content}</span>
                </div>
                <button
                  type="button"
                  className="icon-btn"
                  aria-label="Cancel reply"
                  onClick={() => setReplyingTo(null)}
                >
                  ✕
                </button>
              </div>
            )}

            <div className="composer-bar">
              <button
                type="button"
                className="icon-btn composer-attach"
                aria-label="Attach file"
                title="Attach file"
                disabled={activePeerBlocked}
                onClick={() => void handleSendFile()}
              >
                <PaperclipIcon />
              </button>
              <textarea
                ref={composerRef}
                rows={1}
                disabled={activePeerBlocked}
                value={composerText}
                onChange={(e) => {
                  setComposerText(e.target.value);
                  e.target.style.height = 'auto';
                  e.target.style.height = `${Math.min(e.target.scrollHeight, 128)}px`;
                }}
                onKeyDown={(e) => {
                  if (e.key === 'Escape' && replyingTo) {
                    e.preventDefault();
                    setReplyingTo(null);
                  } else if (e.key === 'Enter' && !e.shiftKey) {
                    e.preventDefault();
                    void handleSendMessage();
                  }
                }}
                placeholder={activePeerBlocked ? 'Unblock to send messages…' : `Message ${activeTitle}`}
              />
              <button
                type="button"
                className="composer-send"
                aria-label="Send message"
                title="Send"
                disabled={activePeerBlocked || sendingMessage || !composerText.trim()}
                onClick={() => void handleSendMessage()}
              >
                <SendIcon />
              </button>
            </div>
          </div>
        )}
      </main>

      <NewChatModal
        open={showNewChatModal}
        existingContacts={contacts}
        ownPeerId={identity?.peerId ?? null}
        ownHandle={identity?.handle ?? null}
        onClose={() => setShowNewChatModal(false)}
        onResolveHandle={handleResolveHandle}
        onStartChat={handleStartChat}
      />

      <SettingsModal
        open={showSettingsModal}
        identity={identity}
        vaultStatus={vaultStatus}
        blockedPeers={blockedPeers}
        contacts={contacts}
        onSaveHandle={handleSaveHandle}
        onSetPassphrase={handleSetPassphrase}
        onUnblockPeer={(peerId) => handleToggleBlocked(peerId, false)}
        onCopy={(text) => window.p2pBridge.copyText(text)}
        onClose={() => setShowSettingsModal(false)}
      />

      <SafetyModal
        open={showSafetyModal}
        peerId={activeThread?.peerId ?? null}
        peerTitle={activeTitle || 'Contact'}
        peerHandle={activeThread?.handle ?? null}
        verified={activeThread?.verified ?? false}
        isBlocked={activePeerBlocked}
        hasIdentityMismatch={activePeerUntrusted}
        onClose={() => setShowSafetyModal(false)}
        onFetchSafetyNumber={handleFetchSafetyNumber}
        onToggleVerified={handleToggleVerified}
        onResetSession={handleResetSession}
        onToggleBlocked={handleToggleBlocked}
        onCopy={(text) => window.p2pBridge.copyText(text)}
      />
    </div>
  );
}
