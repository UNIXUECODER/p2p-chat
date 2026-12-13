import type { ContactDto, ConversationDto, DeliveryState, MessageDto } from './types';

export interface ChatThreadItem {
  conversationId: string;
  peerId: string | null;
  title: string;
  type: 'DIRECT' | 'GROUP' | string;
  verified: boolean;
  hasHistory: boolean;
  sortKeyMs: number;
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

/**
 * ContactService.addContact saves contacts and peer_routes, while Conversation rows are created
 * lazily upon the first message. Merging both lists lets newly added contacts be clicked at once.
 */
export function mergeChatThreads(
  ownPeerId: string | null,
  conversations: ConversationDto[],
  contacts: ContactDto[]
): ChatThreadItem[] {
  const byId = new Map<string, ChatThreadItem>();
  const contactsByPeer = new Map<string, ContactDto>();
  for (const contact of contacts) {
    contactsByPeer.set(contact.peerId, contact);
  }

  for (const conv of conversations) {
    const peerId = ownPeerId && conv.type === 'DIRECT'
      ? resolveDirectPeerId(conv.conversationId, ownPeerId)
      : null;
    const contact = peerId ? contactsByPeer.get(peerId) : undefined;
    byId.set(conv.conversationId, {
      conversationId: conv.conversationId,
      peerId,
      title: contact?.displayName || conv.name || peerId || conv.conversationId,
      type: conv.type,
      verified: contact?.verified ?? false,
      hasHistory: true,
      sortKeyMs: conv.createdAt
    });
  }

  if (ownPeerId) {
    for (const contact of contacts) {
      const conversationId = directConversationId(ownPeerId, contact.peerId);
      if (byId.has(conversationId)) {
        continue;
      }
      byId.set(conversationId, {
        conversationId,
        peerId: contact.peerId,
        title: contact.displayName || contact.peerId,
        type: 'DIRECT',
        verified: contact.verified,
        hasHistory: false,
        sortKeyMs: contact.addedAt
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

export function deliveryStateRank(state: DeliveryState): number {
  return DELIVERY_RANK[state] ?? -1;
}

/** Monotonic update matching SqliteStorageService#updateDeliveryState. */
export function applyDeliveryStateUpdate(
  messages: MessageDto[],
  messageId: string,
  newState: DeliveryState
): MessageDto[] {
  const targetRank = deliveryStateRank(newState);
  let changed = false;
  const next = messages.map((msg) => {
    if (msg.messageId !== messageId) {
      return msg;
    }
    if (deliveryStateRank(msg.state) >= targetRank) {
      return msg;
    }
    changed = true;
    return { ...msg, state: newState };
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
    const copy = [...messages];
    copy[existingIdx] = { ...incoming, state: bestState };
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

export interface DecodedInvitePreview {
  peerId: string;
  discoveryAddress: string | null;
  displayName: string | null;
}

export function decodeInvitePayload(inviteCode: string): DecodedInvitePreview | null {
  try {
    const trimmed = inviteCode.trim();
    if (!trimmed) {
      return null;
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
