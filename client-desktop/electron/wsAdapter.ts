import WebSocket from 'ws';
import type { SocketFactory, SocketLike } from './rpcClient';

export const createNodeWebSocketFactory: SocketFactory = (url: string): SocketLike => {
  // Node ws omits the HTTP Origin header unless explicitly set, which matches HandshakeAuthHandler's
  // non-browser/Electron main-process path in DaemonWebSocketServer.
  const ws = new WebSocket(url);

  return {
    send(data: string) {
      ws.send(data);
    },
    close(code?: number, reason?: string) {
      ws.close(code, reason);
    },
    onOpen(handler: () => void) {
      ws.on('open', handler);
    },
    onMessage(handler: (data: string) => void) {
      ws.on('message', (raw) => {
        handler(typeof raw === 'string' ? raw : raw.toString('utf8'));
      });
    },
    onError(handler: (err: Error) => void) {
      ws.on('error', handler);
    },
    onClose(handler: (code: number, reason: string) => void) {
      ws.on('close', (code, reason) => {
        handler(code, reason.toString('utf8'));
      });
    }
  };
};
