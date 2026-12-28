import { describe, expect, it } from 'vitest';
import {
  applyDeliveryStateUpdate,
  decodeInvitePayload,
  describeFailureReason,
  directConversationId,
  friendlyFailureMessage,
  friendlyThreadTitle,
  hydrateFileTransfers,
  isSameMessageGroup,
  looksLikeRawPeerId,
  mergeChatThreads,
  normalizeHistoryResponse,
  parseContactInput,
  resolveDirectPeerId,
  upsertOrderedMessage
} from '../shared/chatLogic';
import type {
  ContactDto,
  ConversationDto,
  MessageDto,
  PersistedFileTransferDto
} from '../shared/types';

describe('directConversationId and resolveDirectPeerId', () => {
  it('orders peer IDs lexicographically identically across both peers', () => {
    const a = '12D3KooWAlpha';
    const b = '12D3KooWZeta';
    expect(directConversationId(a, b)).toBe('direct-12D3KooWAlpha-12D3KooWZeta');
    expect(directConversationId(b, a)).toBe('direct-12D3KooWAlpha-12D3KooWZeta');
  });

  it('recovers the counterparty from a direct conversation ID', () => {
    const convId = 'direct-12D3KooWAlice-12D3KooWBob';
    expect(resolveDirectPeerId(convId, '12D3KooWAlice')).toBe('12D3KooWBob');
    expect(resolveDirectPeerId(convId, '12D3KooWBob')).toBe('12D3KooWAlice');
    expect(resolveDirectPeerId(convId, '12D3KooWOwner')).toBeNull();
    expect(resolveDirectPeerId('group-123', '12D3KooWAlice')).toBeNull();
  });
});

describe('mergeChatThreads', () => {
  it('flags unaccepted senders and tells unnamed ones apart by ID', () => {
    const own = '12D3KooWMe';
    const stranger = '12D3KooWStrangerStrangerStrangerStrangerStrangerXYZ123';
    const contacts = [
      { peerId: stranger, displayName: stranger, verified: false, addedAt: 1, accepted: false },
      { peerId: '12D3KooWBob', displayName: 'Bob', verified: false, addedAt: 2, accepted: true }
    ];
    const conversations: ConversationDto[] = [
      { conversationId: directConversationId(own, stranger), type: 'DIRECT', name: stranger, createdAt: 1 }
    ];

    const threads = mergeChatThreads(own, conversations, contacts);
    const unknown = threads.find((t) => t.peerId === stranger)!;
    expect(unknown.isNew).toBe(true);
    expect(unknown.title).toBe('ID …XYZ123');
    expect(threads.find((t) => t.peerId === '12D3KooWBob')!.isNew).toBe(false);
  });

  it('merges lazy conversations with newly added contacts that have no messages yet', () => {
    const own = '12D3KooWMe';
    const conversations: ConversationDto[] = [
      { conversationId: 'direct-12D3KooWAlice-12D3KooWMe', type: 'DIRECT', name: null, createdAt: 2000 }
    ];
    const contacts: ContactDto[] = [
      { peerId: '12D3KooWAlice', displayName: 'Alice', verified: true, addedAt: 1000 },
      { peerId: '12D3KooWBob', displayName: 'Bob', verified: false, addedAt: 3000 }
    ];

    const threads = mergeChatThreads(own, conversations, contacts);
    expect(threads).toHaveLength(2);
    expect(threads[0].peerId).toBe('12D3KooWBob');
    expect(threads[0].hasHistory).toBe(false);
    expect(threads[0].conversationId).toBe('direct-12D3KooWBob-12D3KooWMe');
    expect(threads[1].title).toBe('Alice');
    expect(threads[1].hasHistory).toBe(true);
    expect(threads[1].verified).toBe(true);
  });
});

describe('monotonic delivery state updates & HLC ordering', () => {
  const baseMsg: MessageDto = {
    messageId: 'm1',
    conversationId: 'direct-a-b',
    senderPeerId: 'a',
    senderDeviceId: '0',
    hlcTimestamp: '0000001700000000002-0000000000-a',
    contentType: 'text/plain',
    content: 'hi',
    state: 'DELIVERED'
  };

  it('never regresses delivery state backward', () => {
    const unchanged = applyDeliveryStateUpdate([baseMsg], 'm1', 'SENT');
    expect(unchanged[0].state).toBe('DELIVERED');

    const advanced = applyDeliveryStateUpdate([baseMsg], 'm1', 'READ');
    expect(advanced[0].state).toBe('READ');
  });

  it('inserts messages in HLC order and preserves highest state on upsert', () => {
    const earlier: MessageDto = {
      ...baseMsg,
      messageId: 'm0',
      hlcTimestamp: '0000001700000000001-0000000000-a',
      state: 'SENT'
    };
    let list = upsertOrderedMessage([baseMsg], earlier);
    expect(list.map((m) => m.messageId)).toEqual(['m0', 'm1']);

    // Re-upserting an older state snapshot from history should not regress DELIVERED -> SENT.
    list = upsertOrderedMessage(list, { ...baseMsg, state: 'SENT' });
    expect(list[1].state).toBe('DELIVERED');
  });

  it('tracks failureReason on FAILED and clears it when retried to SENT', () => {
    const sending: MessageDto = { ...baseMsg, state: 'SENDING' };
    const failed = applyDeliveryStateUpdate([sending], 'm1', 'FAILED', 'RELAY_MISMATCH');
    expect(failed[0].state).toBe('FAILED');
    expect(failed[0].failureReason).toBe('RELAY_MISMATCH');
    expect(describeFailureReason(failed[0].failureReason)).toContain('Different relay');

    const retried = applyDeliveryStateUpdate(failed, 'm1', 'SENT');
    expect(retried[0].state).toBe('SENT');
    expect(retried[0].failureReason).toBeUndefined();
  });

  it('marks an unconfirmed SENT message FAILED only on expiry, and accepts a late receipt', () => {
    const sent: MessageDto = { ...baseMsg, state: 'SENT' };
    expect(applyDeliveryStateUpdate([sent], 'm1', 'FAILED', 'UNREACHABLE')[0].state).toBe('SENT');

    const expired = applyDeliveryStateUpdate([sent], 'm1', 'FAILED', 'EXPIRED');
    expect(expired[0].state).toBe('FAILED');
    expect(expired[0].failureReason).toBe('EXPIRED');
    expect(applyDeliveryStateUpdate(expired, 'm1', 'DELIVERED')[0].state).toBe('DELIVERED');

    const delivered: MessageDto = { ...baseMsg, state: 'DELIVERED' };
    expect(applyDeliveryStateUpdate([delivered], 'm1', 'FAILED', 'EXPIRED')[0].state).toBe('DELIVERED');
  });

  it('normalizes F-11c paginated history responses and legacy arrays', () => {
    const page = normalizeHistoryResponse({
      messages: [baseMsg],
      nextBefore: '0000001700000000002-0000000000-a'
    });
    expect(page.messages).toHaveLength(1);
    expect(page.nextBefore).toBe('0000001700000000002-0000000000-a');

    const legacy = normalizeHistoryResponse([baseMsg]);
    expect(legacy.messages).toHaveLength(1);
    expect(legacy.nextBefore).toBeNull();
  });
});

describe('decodeInvitePayload', () => {
  it('decodes base64url invite codes and rejects invalid payloads cleanly', () => {
    const code =
      'eyJwIjoiMTJEM0tvb1dEZ1IzenBjcDdjZ2pMMXpjUVdrd1hmSGF4cWtmb0g2MkRDOHczOVZENXZuayIsImQiOiIvaXA2Lzo6L3RjcC85MTAwL3AycC8xMkQzS29vV0NoVVJYeHZ3MmRSQnJVMlJCWnl6YlZ0elR4WGpkSHg1N05ycFRrODk4N0VEIiwibiI6ImFub255bW91cyJ9';
    expect(decodeInvitePayload(code)).toEqual({
      peerId: '12D3KooWDgR3zpcp7cgjL1zcQWkwXfHaxqkfoH62DC8w39VD5vnk',
      discoveryAddress: '/ip6/::/tcp/9100/p2p/12D3KooWChURXxvw2dRBrU2RBZyzbVtzTxXjdHx57NrpTk8987ED',
      displayName: 'anonymous'
    });
    expect(decodeInvitePayload('invalid-code-test')).toBeNull();
  });

  it('decodes p2pchat://invite/ deep links stripping query strings and trailing slashes', () => {
    const code =
      'eyJwIjoiMTJEM0tvb1dEZ1IzenBjcDdjZ2pMMXpjUVdrd1hmSGF4cWtmb0g2MkRDOHczOVZENXZuayIsImQiOiIvaXA2Lzo6L3RjcC85MTAwL3AycC8xMkQzS29vV0NoVVJYeHZ3MmRSQnJVMlJCWnl6YlZ0elR4WGpkSHg1N05ycFRrODk4N0VEIiwibiI6ImFub255bW91cyJ9';
    expect(decodeInvitePayload(`p2pchat://invite/${code}/?foo=1`)).toEqual({
      peerId: '12D3KooWDgR3zpcp7cgjL1zcQWkwXfHaxqkfoH62DC8w39VD5vnk',
      discoveryAddress: '/ip6/::/tcp/9100/p2p/12D3KooWChURXxvw2dRBrU2RBZyzbVtzTxXjdHx57NrpTk8987ED',
      displayName: 'anonymous'
    });
  });
});

describe('parseContactInput and describeFailureReason', () => {
  it('parses handles, @handle@relay, p2pchat://u/ links, invalid handles, invites, and unknown text', () => {
    expect(parseContactInput('  ')).toEqual({ kind: 'empty' });
    expect(parseContactInput('@Alice')).toEqual({
      kind: 'handle',
      handle: '@alice',
      bareHandle: 'alice',
      discoveryAddress: null,
      normalizedInput: '@Alice'
    });
    expect(parseContactInput('@alice@/ip4/203.0.113.10/tcp/9100/p2p/12D3KooWRelay')).toEqual({
      kind: 'handle',
      handle: '@alice',
      bareHandle: 'alice',
      discoveryAddress: '/ip4/203.0.113.10/tcp/9100/p2p/12D3KooWRelay',
      normalizedInput: '@alice@/ip4/203.0.113.10/tcp/9100/p2p/12D3KooWRelay'
    });
    expect(
      parseContactInput('p2pchat://u/alice?d=%2Fip4%2F203.0.113.10%2Ftcp%2F9100%2Fp2p%2F12D3KooWRelay')
    ).toEqual({
      kind: 'handle',
      handle: '@alice',
      bareHandle: 'alice',
      discoveryAddress: '/ip4/203.0.113.10/tcp/9100/p2p/12D3KooWRelay',
      normalizedInput: 'p2pchat://u/alice?d=%2Fip4%2F203.0.113.10%2Ftcp%2F9100%2Fp2p%2F12D3KooWRelay'
    });
    expect(parseContactInput('@a').kind).toBe('invalid-handle');
    const code =
      'eyJwIjoiMTJEM0tvb1dEZ1IzenBjcDdjZ2pMMXpjUVdrd1hmSGF4cWtmb0g2MkRDOHczOVZENXZuayIsIm4iOiJBbGljZSJ9';
    expect(parseContactInput(`p2pchat://invite/${code}`).kind).toBe('invite');
    expect(parseContactInput('not-an-invite')).toEqual({
      kind: 'unknown',
      normalizedInput: 'not-an-invite'
    });
  });

  it('describes PEER_BLOCKED cleanly', () => {
    expect(describeFailureReason('PEER_BLOCKED')).toContain('blocked');
  });
});

describe('mergeChatThreads blocked flag & hydrateFileTransfers', () => {
  it('marks blocked threads when blockedPeerIds contains the peer', () => {
    const own = '12D3KooWMe';
    const conversations: ConversationDto[] = [
      { conversationId: 'direct-12D3KooWAlice-12D3KooWMe', type: 'DIRECT', name: '12D3KooWAlice', createdAt: 2000 }
    ];
    const contacts: ContactDto[] = [
      { peerId: '12D3KooWAlice', displayName: 'Alice', verified: false, addedAt: 1000 }
    ];
    const threads = mergeChatThreads(own, conversations, contacts, undefined, new Set(['12D3KooWAlice']));
    expect(threads[0].blocked).toBe(true);
  });

  it('hydrates incoming and outgoing transfers, preserves higher live chunk counts, and respects dismissedIds', () => {
    const own = '12D3KooWMe';
    const persisted: PersistedFileTransferDto[] = [
      {
        transferId: 'tx-in',
        conversationId: 'direct-12D3KooWBob-12D3KooWMe',
        fileName: 'photo.png',
        fileSize: 4096,
        fileHash: 'abc',
        chunkSize: 1024,
        totalChunks: 4,
        chunksReceived: 1,
        state: 'IN_PROGRESS',
        direction: 'INCOMING',
        peerId: null,
        localPath: 'C:/dl/photo.png',
        createdAt: 2000
      },
      {
        transferId: 'tx-out',
        conversationId: 'direct-12D3KooWBob-12D3KooWMe',
        fileName: 'notes.pdf',
        fileSize: 8192,
        fileHash: 'def',
        chunkSize: 1024,
        totalChunks: 8,
        chunksReceived: 8,
        state: 'COMPLETED',
        direction: 'OUTGOING',
        peerId: '12D3KooWBob',
        localPath: 'C:/docs/notes.pdf',
        createdAt: 3000
      },
      {
        transferId: 'tx-dismissed',
        conversationId: 'direct-12D3KooWBob-12D3KooWMe',
        fileName: 'old.zip',
        fileSize: 100,
        fileHash: 'ghi',
        chunkSize: 100,
        totalChunks: 1,
        chunksReceived: 1,
        state: 'COMPLETED',
        direction: 'INCOMING',
        peerId: '12D3KooWBob',
        localPath: null,
        createdAt: 1000
      }
    ];

    const hydrated = hydrateFileTransfers(
      own,
      persisted,
      [
        {
          transferId: 'tx-in',
          senderPeerId: '12D3KooWBob',
          fileName: 'photo.png',
          fileSize: 4096,
          conversationId: 'direct-12D3KooWBob-12D3KooWMe',
          receivedAt: 2000,
          chunksReceived: 3,
          totalChunks: 4,
          state: 'IN_PROGRESS'
        }
      ],
      [],
      new Set(['tx-dismissed'])
    );

    expect(hydrated.incoming).toHaveLength(1);
    expect(hydrated.incoming[0].senderPeerId).toBe('12D3KooWBob');
    expect(hydrated.incoming[0].chunksReceived).toBe(3);
    expect(hydrated.incoming[0].savePath).toBe('C:/dl/photo.png');

    expect(hydrated.outgoing).toHaveLength(1);
    expect(hydrated.outgoing[0].filePath).toBe('C:/docs/notes.pdf');
    expect(hydrated.outgoing[0].fileSize).toBe(8192);
    expect(hydrated.outgoing[0].chunksReceived).toBe(8);
  });
});

describe('consumer presentation helpers', () => {
  it('hides raw Peer IDs behind @handle or fallback label', () => {
    const rawId = '12D3KooWQJwoJjfuvVkWwLcjrj5TnhBWTXdPG5dMoWQHJxJB4hFm';
    expect(looksLikeRawPeerId(rawId)).toBe(true);
    expect(looksLikeRawPeerId('Alice')).toBe(false);
    expect(friendlyThreadTitle('Alice', '@alice')).toBe('Alice');
    expect(friendlyThreadTitle(rawId, 'bob')).toBe('@bob');
    expect(friendlyThreadTitle(rawId, null)).toBe('New Contact');
    expect(friendlyFailureMessage('UNREACHABLE')).toContain('Waiting');
  });

  it('groups consecutive messages from the same sender within 3 minutes on the same day', () => {
    const t0 = Date.UTC(2026, 11, 25, 10, 0, 0);
    const m1: MessageDto = {
      messageId: 'm1',
      conversationId: 'c1',
      senderPeerId: 'alice',
      senderDeviceId: '0',
      hlcTimestamp: `${String(t0).padStart(19, '0')}-0000000000-alice`,
      contentType: 'text/plain',
      content: 'hi',
      state: 'SENT'
    };
    const m2: MessageDto = {
      ...m1,
      messageId: 'm2',
      hlcTimestamp: `${String(t0 + 60_000).padStart(19, '0')}-0000000000-alice`
    };
    const m3Later: MessageDto = {
      ...m1,
      messageId: 'm3',
      hlcTimestamp: `${String(t0 + 300_000).padStart(19, '0')}-0000000000-alice`
    };
    const m4Other: MessageDto = {
      ...m2,
      messageId: 'm4',
      senderPeerId: 'bob'
    };

    expect(isSameMessageGroup(undefined, m1)).toBe(false);
    expect(isSameMessageGroup(m1, m2)).toBe(true);
    expect(isSameMessageGroup(m2, m3Later)).toBe(false);
    expect(isSameMessageGroup(m1, m4Other)).toBe(false);
  });
});
