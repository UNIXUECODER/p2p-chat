import { describe, expect, it } from 'vitest';
import { DaemonRpcClient, JsonRpcClientError, parseDaemonEvent, type SocketLike } from '../electron/rpcClient';
import type { DaemonEvent } from '../shared/types';

class FakeSocket implements SocketLike {
  readonly sent: string[] = [];
  private openHandler?: () => void;
  private messageHandler?: (data: string) => void;
  private closeHandler?: (code: number, reason: string) => void;

  send(data: string): void {
    this.sent.push(data);
  }

  close(code = 1000, reason = ''): void {
    this.closeHandler?.(code, reason);
  }

  onOpen(handler: () => void): void {
    this.openHandler = handler;
  }

  onMessage(handler: (data: string) => void): void {
    this.messageHandler = handler;
  }

  onError(_handler: (err: Error) => void): void {}

  onClose(handler: (code: number, reason: string) => void): void {
    this.closeHandler = handler;
  }

  triggerOpen(): void {
    this.openHandler?.();
  }

  triggerMessage(data: unknown): void {
    this.messageHandler?.(JSON.stringify(data));
  }

  triggerDrop(code = 1006, reason = 'dropped'): void {
    this.closeHandler?.(code, reason);
  }
}

describe('DaemonRpcClient', () => {
  it('correlates requests and propagates JsonRpcClientError codes', async () => {
    let socket!: FakeSocket;
    const client = new DaemonRpcClient(() => {
      socket = new FakeSocket();
      queueMicrotask(() => socket.triggerOpen());
      return socket;
    }, 5_000);

    await client.connect('ws://127.0.0.1:9400/v1?token=abc');

    const callPromise = client.call<{ peerId: string }>('identity.get');
    const req = JSON.parse(socket.sent[0]) as { jsonrpc: string; id: number; method: string };
    expect(req).toEqual({ jsonrpc: '2.0', id: 1, method: 'identity.get', params: {} });

    socket.triggerMessage({ jsonrpc: '2.0', id: 1, result: { peerId: '12D3KooWTest' } });
    await expect(callPromise).resolves.toEqual({ peerId: '12D3KooWTest' });

    const failPromise = client.call('contacts.add', { inviteCode: 'bad' });
    socket.triggerMessage({
      jsonrpc: '2.0',
      id: 2,
      error: { code: -32002, message: 'MALFORMED_RECORD' }
    });
    await expect(failPromise).rejects.toMatchObject({
      name: 'JsonRpcClientError',
      code: -32002,
      message: 'MALFORMED_RECORD'
    } satisfies Partial<JsonRpcClientError>);

    client.close();
  });

  it('dispatches live daemon push events and notifies unexpected disconnects', async () => {
    let socket!: FakeSocket;
    const client = new DaemonRpcClient(() => {
      socket = new FakeSocket();
      queueMicrotask(() => socket.triggerOpen());
      return socket;
    });

    const events: DaemonEvent[] = [];
    const disconnects: string[] = [];
    client.onEvent((e) => events.push(e));
    client.onDisconnect((r) => disconnects.push(r));

    await client.connect('ws://127.0.0.1:9400/v1?token=abc');

    socket.triggerMessage({
      jsonrpc: '2.0',
      method: 'event.message.received',
      params: {
        messageId: 'm1',
        conversationId: 'direct-a-b',
        senderPeerId: 'b',
        senderDeviceId: '0',
        hlcTimestamp: '0000001700000000000-0000000000-b',
        contentType: 'text/plain',
        content: 'hello',
        state: 'DELIVERED'
      }
    });

    socket.triggerMessage({
      jsonrpc: '2.0',
      method: 'event.file.offerReceived',
      params: { transferId: 't1', senderPeerId: 'b', fileName: 'photo.png', fileSize: 2048 }
    });

    socket.triggerMessage({
      jsonrpc: '2.0',
      method: 'event.message.deliveryStateChanged',
      params: { messageId: 'm2', state: 'FAILED', failureReason: 'RELAY_MISMATCH' }
    });

    expect(events).toHaveLength(3);
    expect(events[0]).toMatchObject({ event: 'message.received', payload: { messageId: 'm1', content: 'hello' } });
    expect(events[1]).toMatchObject({ event: 'file.offerReceived', payload: { transferId: 't1', fileName: 'photo.png' } });
    expect(events[2]).toMatchObject({
      event: 'message.deliveryStateChanged',
      payload: { messageId: 'm2', state: 'FAILED', failureReason: 'RELAY_MISMATCH' }
    });

    socket.triggerDrop(1006, 'connection lost');
    expect(disconnects).toHaveLength(1);
  });

  it('ignores stale close events from a replaced socket after reconnect', async () => {
    const sockets: FakeSocket[] = [];
    const client = new DaemonRpcClient(() => {
      const s = new FakeSocket();
      sockets.push(s);
      queueMicrotask(() => s.triggerOpen());
      return s;
    });

    const disconnects: string[] = [];
    client.onDisconnect((r) => disconnects.push(r));

    await client.connect('ws://127.0.0.1:9400/v1?token=one');
    await client.connect('ws://127.0.0.1:9400/v1?token=two');

    // Simulate delayed close callback arriving on socket #1 after socket #2 is active.
    sockets[0].triggerDrop(1006, 'late close');
    expect(disconnects).toHaveLength(0);
    expect(client.isConnected).toBe(true);

    client.close();
  });

  it('parses event.message.unreadable', () => {
    expect(parseDaemonEvent('event.message.unreadable', { peerId: '12D3KooWAlice' })).toEqual({
      event: 'message.unreadable',
      payload: { peerId: '12D3KooWAlice' }
    });
  });

  it('parses event.security.identityChanged and LOCKED network.statusChanged events', () => {
    const idChanged = parseDaemonEvent('event.security.identityChanged', {
      peerId: '12D3KooWBob',
      direction: 'OUTBOUND'
    });
    expect(idChanged).toEqual({
      event: 'security.identityChanged',
      payload: { peerId: '12D3KooWBob', direction: 'OUTBOUND' }
    });

    const locked = parseDaemonEvent('event.network.statusChanged', {
      state: 'LOCKED',
      peerId: '12D3KooWMe',
      displayName: 'Alice',
      listenAddresses: [],
      relayConnected: false,
      connectedPeerCount: 0,
      relayState: 'LOCKED'
    });
    expect(locked).toMatchObject({
      event: 'network.statusChanged',
      payload: { state: 'LOCKED', relayState: 'LOCKED', peerId: '12D3KooWMe' }
    });
  });
});
