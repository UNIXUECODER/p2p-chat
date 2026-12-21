import { describe, expect, it } from 'vitest';
import {
  applyDeliveryStateUpdate,
  decodeInvitePayload,
  describeFailureReason,
  directConversationId,
  mergeChatThreads,
  normalizeHistoryResponse,
  resolveDirectPeerId,
  upsertOrderedMessage
} from '../shared/chatLogic';
import type { ContactDto, ConversationDto, MessageDto } from '../shared/types';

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
});
