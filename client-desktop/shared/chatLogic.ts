import type {
  ContactDto,
  ConversationDto,
  DeliveryState,
  FileOfferDto,
  MessageDto,
  MessagesHistoryPageDto,
  OutgoingTransferDto,
  PersistedFileTransferDto
} from './types';

export interface ChatThreadItem {
  conversationId: string;
  peerId: string | null;
  title: string;
  handle?: string | null;
  type: 'DIRECT' | 'GROUP' | string;
  verified: boolean;
  blocked?: boolean;
  /** The user has not added or accepted this person. */
  isNew?: boolean;
  hasHistory: boolean;
  sortKeyMs: number;
  lastMessagePreview?: string;
}

const DELIVERY_RANK: Record<DeliveryState, number> = {
  SENDING: 0,
  FAILED: 1,
  SENT: 2,
  DELIVERED: 3,
  READ: 4
};

/**
 * Mirrors com.p2pchat.model.ConversationIds#direct: "direct-<min>-<max>" using
 * standard lexicographical UTF-16 code-unit order (matching Java String.compareTo).
 */
export function directConversationId(peerA: string, peerB: string): string {
  return peerA <= peerB ? `direct-${peerA}-${peerB}` : `direct-${peerB}-${peerA}`;
}

/**
 * Recovers the other peer in a "direct-<peerA>-<peerB>" conversation id.
 * Base58 peer IDs contain no '-', so the first '-' after "direct-" is the separator.
 */
export function resolveDirectPeerId(conversationId: string, ownPeerId: string): string | null {
  if (!conversationId.startsWith('direct-')) {
    return null;
  }
  const remainder = conversationId.slice('direct-'.length);
  const splitIdx = remainder.indexOf('-');
  if (splitIdx <= 0 || splitIdx >= remainder.length - 1) {
    return null;
  }
  const peerA = remainder.slice(0, splitIdx);
  const peerB = remainder.slice(splitIdx + 1);
  if (peerA === ownPeerId) {
    return peerB;
  }
  if (peerB === ownPeerId) {
    return peerA;
  }
  return null;
}

export function hlcPhysicalMs(hlcTimestamp: string | null | undefined): number | null {
  if (!hlcTimestamp) {
    return null;
  }
  const dash = hlcTimestamp.indexOf('-');
  const prefix = dash > 0 ? hlcTimestamp.slice(0, dash) : hlcTimestamp.slice(0, 19);
  const parsed = Number.parseInt(prefix, 10);
  return Number.isFinite(parsed) ? parsed : null;
}

/**
 * Merges persisted conversations and contacts into unified sidebar thread items,
 * prioritizing real message activity when loaded or falling back to creation timestamps.
 */
export function mergeChatThreads(
  ownPeerId: string | null,
  conversations: ConversationDto[],
  contacts: ContactDto[],
  messagesByConv?: Record<string, MessageDto[]>,
  blockedPeerIds?: ReadonlySet<string>
): ChatThreadItem[] {
  const byId = new Map<string, ChatThreadItem>();
  const contactsByPeer = new Map<string, ContactDto>();
  for (const contact of contacts) {
    contactsByPeer.set(contact.peerId, contact);
  }

  for (const conv of conversations) {
    let peerId: string | null = null;
    if (conv.type === 'DIRECT') {
      if (ownPeerId) {
        peerId = resolveDirectPeerId(conv.conversationId, ownPeerId);
      }
      if (!peerId && conv.name && conv.name !== ownPeerId) {
        peerId = conv.name;
      }
    }
    const contact = peerId ? contactsByPeer.get(peerId) : undefined;
    const loadedMsgs = messagesByConv?.[conv.conversationId];
    const lastMsg = loadedMsgs && loadedMsgs.length > 0 ? loadedMsgs[loadedMsgs.length - 1] : undefined;
    const lastMsgMs = lastMsg ? hlcPhysicalMs(lastMsg.hlcTimestamp) : null;
    // F-11b creates empty conversation rows at contacts.add time with name === peerId.
    // If messagesByConv has an explicit empty array loaded, reflect hasHistory accurately;
    // when messagesByConv wasn't passed (e.g. unit tests), preserve legacy hasHistory=true for existing conversations.
    const hasLoadedState = messagesByConv !== undefined && conv.conversationId in messagesByConv;
    const hasHistory = hasLoadedState ? Boolean(lastMsg) : true;

    const isNew = Boolean(peerId && (!contact || contact.accepted === false));
    const named =
      contact?.displayName ||
      (conv.name && conv.name !== peerId ? conv.name : null) ||
      peerId ||
      conv.conversationId;
    // Two unnamed strangers must not both read "New Contact".
    const title =
      isNew && !contact?.handle && peerId && looksLikeRawPeerId(named) ? `ID …${peerId.slice(-6)}` : named;

    byId.set(conv.conversationId, {
      conversationId: conv.conversationId,
      peerId,
      title,
      handle: contact?.handle ?? null,
      type: conv.type,
      verified: contact?.verified ?? false,
      blocked: Boolean(peerId && blockedPeerIds?.has(peerId)),
      isNew,
      hasHistory,
      sortKeyMs: lastMsgMs ?? conv.createdAt,
      lastMessagePreview: lastMsg?.content
    });
  }

  if (ownPeerId) {
    for (const contact of contacts) {
      const conversationId = directConversationId(ownPeerId, contact.peerId);
      if (byId.has(conversationId)) {
        continue;
      }
      const loadedMsgs = messagesByConv?.[conversationId];
      const lastMsg = loadedMsgs && loadedMsgs.length > 0 ? loadedMsgs[loadedMsgs.length - 1] : undefined;
      const lastMsgMs = lastMsg ? hlcPhysicalMs(lastMsg.hlcTimestamp) : null;
      byId.set(conversationId, {
        conversationId,
        peerId: contact.peerId,
        title: contact.displayName || contact.peerId,
        handle: contact.handle ?? null,
        type: 'DIRECT',
        verified: contact.verified,
        isNew: contact.accepted === false,
        blocked: Boolean(blockedPeerIds?.has(contact.peerId)),
        hasHistory: Boolean(lastMsg),
        sortKeyMs: lastMsgMs ?? contact.addedAt,
        lastMessagePreview: lastMsg?.content
      });
    }
  }

  return Array.from(byId.values()).sort((a, b) => {
    if (b.sortKeyMs !== a.sortKeyMs) {
      return b.sortKeyMs - a.sortKeyMs;
    }
    return a.conversationId < b.conversationId ? -1 : a.conversationId > b.conversationId ? 1 : 0;
  });
}

/** Normalizes both the F-11c `{ messages, nextBefore }` envelope and legacy array responses. */
export function normalizeHistoryResponse(raw: unknown): MessagesHistoryPageDto {
  if (Array.isArray(raw)) {
    return { messages: raw as MessageDto[], nextBefore: null };
  }
  if (raw && typeof raw === 'object') {
    const obj = raw as { messages?: unknown; nextBefore?: unknown };
    const messages = Array.isArray(obj.messages) ? (obj.messages as MessageDto[]) : [];
    const nextBefore = typeof obj.nextBefore === 'string' && obj.nextBefore.length > 0 ? obj.nextBefore : null;
    return { messages, nextBefore };
  }
  return { messages: [], nextBefore: null };
}

export function deliveryStateRank(state: DeliveryState): number {
  return DELIVERY_RANK[state] ?? -1;
}

/** Monotonic update matching SqliteStorageService#updateDeliveryState, preserving failureReason updates. */
export function applyDeliveryStateUpdate(
  messages: MessageDto[],
  messageId: string,
  newState: DeliveryState,
  failureReason?: string
): MessageDto[] {
  const targetRank = deliveryStateRank(newState);
  let changed = false;
  const next = messages.map((msg) => {
    if (msg.messageId !== messageId) {
      return msg;
    }
    const currentRank = deliveryStateRank(msg.state);
    // Mirrors StorageService#expireUnconfirmed: the one permitted step down.
    const expiredUnconfirmed =
      msg.state === 'SENT' && newState === 'FAILED' && failureReason === 'EXPIRED';
    if (currentRank > targetRank && !expiredUnconfirmed) {
      return msg;
    }
    if (currentRank === targetRank) {
      if (newState === 'FAILED' && failureReason && msg.failureReason !== failureReason) {
        changed = true;
        return { ...msg, failureReason };
      }
      return msg;
    }
    changed = true;
    const nextReason = newState === 'FAILED' ? failureReason ?? msg.failureReason : undefined;
    return { ...msg, state: newState, failureReason: nextReason };
  });
  return changed ? next : messages;
}

export function upsertOrderedMessage(messages: MessageDto[], incoming: MessageDto): MessageDto[] {
  const existingIdx = messages.findIndex((m) => m.messageId === incoming.messageId);
  if (existingIdx >= 0) {
    const existing = messages[existingIdx];
    const bestState =
      deliveryStateRank(incoming.state) >= deliveryStateRank(existing.state)
        ? incoming.state
        : existing.state;
    const mergedReason =
      bestState === 'FAILED' ? incoming.failureReason ?? existing.failureReason : undefined;
    const copy = [...messages];
    copy[existingIdx] = { ...incoming, state: bestState, failureReason: mergedReason };
    return copy;
  }

  const next = [...messages, incoming];
  next.sort((a, b) =>
    a.hlcTimestamp < b.hlcTimestamp ? -1 : a.hlcTimestamp > b.hlcTimestamp ? 1 : 0
  );
  return next;
}

export function shortPeerId(peerId: string): string {
  if (peerId.length <= 16) {
    return peerId;
  }
  return `${peerId.slice(0, 8)}...${peerId.slice(-6)}`;
}

export function formatBytes(bytes: number): string {
  if (bytes < 1024) {
    return `${bytes} B`;
  }
  const units = ['KiB', 'MiB', 'GiB'];
  let value = bytes / 1024;
  let unitIndex = 0;
  while (value >= 1024 && unitIndex < units.length - 1) {
    value /= 1024;
    unitIndex++;
  }
  return `${value.toFixed(value >= 10 ? 1 : 2)} ${units[unitIndex]}`;
}

export function describeFailureReason(reason?: string): string {
  switch (reason) {
    case 'RELAY_MISMATCH':
      return 'Different relay server — direct connection failed';
    case 'PEER_BLOCKED':
      return 'Peer is blocked — unblock to send messages';
    case 'UNTRUSTED_IDENTITY':
      return 'Safety number / identity key changed — verification required';
    case 'NO_SESSION_NO_BUNDLE':
    case 'NO_SESSION':
      return 'No pre-key bundle cached yet — refresh contact route';
    case 'ENCRYPT_FAILED':
      return 'Encryption error';
    case 'STORAGE':
      return 'Local database write error';
    case 'EXPIRED':
      return 'No delivery confirmation after 7 days';
    case 'UNREACHABLE':
      return 'Peer offline — queued in outbox for automatic retry';
    default:
      return reason ? `Delivery failed (${reason})` : 'Queued for retry';
  }
}

export function avatarInitials(label: string): string {
  const clean = label.trim();
  if (!clean) {
    return '?';
  }
  if (clean.startsWith('12D3KooW') && clean.length > 10) {
    return clean.slice(-2).toUpperCase();
  }
  const parts = clean.split(/\s+/).filter(Boolean);
  if (parts.length >= 2) {
    return (Array.from(parts[0])[0] + Array.from(parts[1])[0]).toUpperCase();
  }
  return Array.from(clean).slice(0, 2).join('').toUpperCase();
}

export function avatarHue(seed: string): number {
  let hash = 0;
  for (let i = 0; i < seed.length; i++) {
    hash = (hash * 31 + seed.charCodeAt(i)) | 0;
  }
  return Math.abs(hash) % 360;
}

export interface DecodedInvitePreview {
  peerId: string;
  discoveryAddress: string | null;
  displayName: string | null;
}

const HANDLE_PATTERN = /^[a-z0-9][a-z0-9_]{2,31}$/;
const INVALID_HANDLE_MESSAGE =
  'Handles must be 3–32 lowercase letters, digits, or underscores (starting with a letter or digit).';

export type ParsedContactInput =
  | { kind: 'empty' }
  | {
      kind: 'handle';
      handle: string;
      bareHandle: string;
      discoveryAddress: string | null;
      normalizedInput: string;
    }
  | { kind: 'invalid-handle'; message: string }
  | { kind: 'invite'; preview: DecodedInvitePreview; normalizedInput: string }
  | { kind: 'unknown'; normalizedInput: string };

export function decodeInvitePayload(inviteCode: string): DecodedInvitePreview | null {
  try {
    let trimmed = inviteCode.trim();
    if (!trimmed) {
      return null;
    }
    if (trimmed.startsWith('p2pchat://invite/')) {
      trimmed = trimmed.slice('p2pchat://invite/'.length);
      const qIdx = trimmed.indexOf('?');
      if (qIdx >= 0) {
        trimmed = trimmed.slice(0, qIdx);
      }
      while (trimmed.endsWith('/')) {
        trimmed = trimmed.slice(0, -1);
      }
      if (!trimmed) {
        return null;
      }
    }
    const base64 = trimmed.replace(/-/g, '+').replace(/_/g, '/');
    const padded = base64 + '='.repeat((4 - (base64.length % 4)) % 4);
    const bytes = Uint8Array.from(atob(padded), (ch) => ch.charCodeAt(0));
    const json = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
    const parsed = JSON.parse(json) as Record<string, unknown>;
    if (!parsed || typeof parsed !== 'object' || typeof parsed.p !== 'string' || !parsed.p.trim()) {
      return null;
    }
    return {
      peerId: parsed.p,
      discoveryAddress: typeof parsed.d === 'string' ? parsed.d : null,
      displayName: typeof parsed.n === 'string' ? parsed.n : null
    };
  } catch {
    return null;
  }
}

export function parseContactInput(raw: string): ParsedContactInput {
  const trimmed = raw.trim();
  if (!trimmed) {
    return { kind: 'empty' };
  }

  if (trimmed.startsWith('@')) {
    const secondAt = trimmed.indexOf('@', 1);
    const handlePart = (secondAt > 1 ? trimmed.slice(1, secondAt) : trimmed.slice(1)).trim().toLowerCase();
    const relayPart = secondAt > 1 ? trimmed.slice(secondAt + 1).trim() : '';
    if (!HANDLE_PATTERN.test(handlePart)) {
      return { kind: 'invalid-handle', message: INVALID_HANDLE_MESSAGE };
    }
    return {
      kind: 'handle',
      handle: `@${handlePart}`,
      bareHandle: handlePart,
      discoveryAddress: relayPart.length > 0 ? relayPart : null,
      normalizedInput: trimmed
    };
  }

  if (trimmed.startsWith('p2pchat://u/')) {
    const rest = trimmed.slice('p2pchat://u/'.length);
    const qIdx = rest.indexOf('?');
    let handlePart = qIdx >= 0 ? rest.slice(0, qIdx) : rest;
    const query = qIdx >= 0 ? rest.slice(qIdx + 1) : '';
    while (handlePart.endsWith('/')) {
      handlePart = handlePart.slice(0, -1);
    }
    const handleLower = handlePart.trim().toLowerCase();
    if (!HANDLE_PATTERN.test(handleLower)) {
      return { kind: 'invalid-handle', message: INVALID_HANDLE_MESSAGE };
    }
    let discoveryAddress: string | null = null;
    if (query) {
      for (const pair of query.split('&')) {
        const eqIdx = pair.indexOf('=');
        if (eqIdx <= 0) {
          continue;
        }
        const key = pair.slice(0, eqIdx);
        const val = pair.slice(eqIdx + 1);
        if (key === 'd' && val) {
          try {
            const decoded = decodeURIComponent(val.replace(/\+/g, '%20')).trim();
            if (decoded) {
              discoveryAddress = decoded;
            }
          } catch {
            // Leave discoveryAddress null on malformed percent-encoding.
          }
          break;
        }
      }
    }
    return {
      kind: 'handle',
      handle: `@${handleLower}`,
      bareHandle: handleLower,
      discoveryAddress,
      normalizedInput: trimmed
    };
  }

  const preview = decodeInvitePayload(trimmed);
  if (preview) {
    return { kind: 'invite', preview, normalizedInput: trimmed };
  }

  return { kind: 'unknown', normalizedInput: trimmed };
}

export function hydrateFileTransfers(
  ownPeerId: string | null,
  persisted: PersistedFileTransferDto[],
  prevIncoming: FileOfferDto[] = [],
  prevOutgoing: OutgoingTransferDto[] = [],
  dismissedIds: ReadonlySet<string> = new Set()
): { incoming: FileOfferDto[]; outgoing: OutgoingTransferDto[] } {
  const prevInMap = new Map<string, FileOfferDto>();
  for (const item of prevIncoming) {
    prevInMap.set(item.transferId, item);
  }
  const prevOutMap = new Map<string, OutgoingTransferDto>();
  for (const item of prevOutgoing) {
    prevOutMap.set(item.transferId, item);
  }

  const seenIds = new Set<string>();
  const incoming: FileOfferDto[] = [];
  const outgoing: OutgoingTransferDto[] = [];

  const sorted = [...persisted].sort((a, b) => (b.createdAt ?? 0) - (a.createdAt ?? 0));

  for (const tx of sorted) {
    if (dismissedIds.has(tx.transferId)) {
      continue;
    }
    seenIds.add(tx.transferId);

    if (String(tx.direction).toUpperCase() === 'OUTGOING') {
      const prevOut = prevOutMap.get(tx.transferId);
      const chunksReceived =
        tx.state === 'COMPLETED'
          ? tx.totalChunks
          : Math.max(tx.chunksReceived, prevOut?.chunksReceived ?? 0);
      outgoing.push({
        transferId: tx.transferId,
        conversationId: tx.conversationId,
        fileName: tx.fileName,
        filePath: tx.localPath ?? prevOut?.filePath ?? tx.fileName,
        fileSize: tx.fileSize,
        chunksReceived,
        totalChunks: tx.totalChunks,
        state: tx.state,
        startedAt: tx.createdAt || prevOut?.startedAt || Date.now(),
        failureReason:
          tx.state === 'COMPLETED' || tx.state === 'IN_PROGRESS' ? undefined : prevOut?.failureReason
      });
    } else {
      const prevIn = prevInMap.get(tx.transferId);
      const senderPeerId =
        tx.peerId ||
        prevIn?.senderPeerId ||
        (ownPeerId ? resolveDirectPeerId(tx.conversationId, ownPeerId) : null) ||
        'unknown';
      const chunksReceived =
        tx.state === 'COMPLETED'
          ? tx.totalChunks
          : Math.max(tx.chunksReceived, prevIn?.chunksReceived ?? 0);
      incoming.push({
        transferId: tx.transferId,
        senderPeerId,
        fileName: tx.fileName,
        fileSize: tx.fileSize,
        conversationId: tx.conversationId,
        receivedAt: tx.createdAt || prevIn?.receivedAt || Date.now(),
        chunksReceived,
        totalChunks: tx.totalChunks,
        state: tx.state,
        savePath: tx.localPath ?? prevIn?.savePath
      });
    }
  }

  for (const item of prevIncoming) {
    if (!seenIds.has(item.transferId) && !dismissedIds.has(item.transferId)) {
      incoming.push(item);
    }
  }
  for (const item of prevOutgoing) {
    if (!seenIds.has(item.transferId) && !dismissedIds.has(item.transferId)) {
      outgoing.push(item);
    }
  }

  return { incoming, outgoing };
}

export function looksLikeRawPeerId(value: string | null | undefined): boolean {
  if (!value) {
    return false;
  }
  const trimmed = value.trim();
  return (trimmed.startsWith('12D3KooW') || trimmed.startsWith('16Uiu2HA')) && trimmed.length >= 32;
}

export function friendlyThreadTitle(title: string | null | undefined, handle?: string | null): string {
  if (title && title.trim() && !looksLikeRawPeerId(title)) {
    return title.trim();
  }
  if (handle && handle.trim()) {
    const clean = handle.trim();
    return clean.startsWith('@') ? clean : `@${clean}`;
  }
  return 'New Contact';
}

export function friendlyFailureMessage(reason?: string): string {
  switch (reason) {
    case 'PEER_BLOCKED':
      return 'You blocked this user';
    case 'UNTRUSTED_IDENTITY':
      return 'Safety code changed — review to resume';
    case 'UNREACHABLE':
      return 'Waiting for recipient to come online…';
    case 'EXPIRED':
      return 'Message expired before delivery';
    default:
      return 'Could not send — tap Retry';
  }
}

export function isSameMessageGroup(prev: MessageDto | undefined, curr: MessageDto): boolean {
  if (!prev || prev.senderPeerId !== curr.senderPeerId) {
    return false;
  }
  const prevMs = hlcPhysicalMs(prev.hlcTimestamp);
  const currMs = hlcPhysicalMs(curr.hlcTimestamp);
  if (prevMs === null || currMs === null) {
    return false;
  }
  const a = new Date(prevMs);
  const b = new Date(currMs);
  const sameDay =
    a.getFullYear() === b.getFullYear() &&
    a.getMonth() === b.getMonth() &&
    a.getDate() === b.getDate();
  return sameDay && Math.abs(currMs - prevMs) <= 180_000;
}
