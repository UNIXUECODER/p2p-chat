import type { DaemonEvent, DeliveryState, MessageDto, NetworkStatusDto, TransferState } from '../shared/types';

export interface SocketLike {
  send(data: string): void;
  close(code?: number, reason?: string): void;
  onOpen(handler: () => void): void;
  onMessage(handler: (data: string) => void): void;
  onError(handler: (err: Error) => void): void;
  onClose(handler: (code: number, reason: string) => void): void;
}

export type SocketFactory = (url: string) => SocketLike;

export class JsonRpcClientError extends Error {
  readonly code: number;
  readonly data?: unknown;

  constructor(code: number, message: string, data?: unknown) {
    super(message);
    this.name = 'JsonRpcClientError';
    this.code = code;
    this.data = data;
  }
}

interface PendingRequest {
  resolve: (value: unknown) => void;
  reject: (err: Error) => void;
  timer: ReturnType<typeof setTimeout>;
}

const DEFAULT_REQUEST_TIMEOUT_MS = 30_000;

export class DaemonRpcClient {
  private readonly socketFactory: SocketFactory;
  private readonly requestTimeoutMs: number;
  private socket: SocketLike | null = null;
  private nextId = 1;
  private readonly pending = new Map<number, PendingRequest>();
  private readonly eventListeners = new Set<(event: DaemonEvent) => void>();
  private readonly disconnectListeners = new Set<(reason: string) => void>();
  private closingExplicitly = false;

  constructor(socketFactory: SocketFactory, requestTimeoutMs = DEFAULT_REQUEST_TIMEOUT_MS) {
    this.socketFactory = socketFactory;
    this.requestTimeoutMs = requestTimeoutMs;
  }

  connect(url: string, connectTimeoutMs = 8_000): Promise<void> {
    this.close();
    this.closingExplicitly = false;

    return new Promise((resolve, reject) => {
      let settled = false;
      const socket = this.socketFactory(url);
      this.socket = socket;

      const connectTimer = setTimeout(() => {
        if (settled) {
          return;
        }
        settled = true;
        this.close();
        reject(new Error(`Timed out connecting to daemon WebSocket after ${connectTimeoutMs} ms.`));
      }, connectTimeoutMs);

      socket.onOpen(() => {
        if (settled || this.socket !== socket) {
          return;
        }
        settled = true;
        clearTimeout(connectTimer);
        resolve();
      });

      socket.onMessage((raw) => {
        if (this.socket !== socket) {
          return;
        }
        this.handleRawFrame(raw);
      });

      socket.onError((err) => {
        if (!settled && this.socket === socket) {
          settled = true;
          clearTimeout(connectTimer);
          this.socket = null;
          reject(err);
        }
      });

      socket.onClose((code, reason) => {
        clearTimeout(connectTimer);
        const message = reason
          ? `Daemon WebSocket closed (code ${code}: ${reason})`
          : `Daemon WebSocket closed (code ${code})`;

        if (!settled) {
          settled = true;
          if (this.socket === socket) {
            this.socket = null;
          }
          reject(new Error(message));
          return;
        }

        if (this.socket !== socket) {
          return;
        }

        const wasExplicit = this.closingExplicitly;
        this.socket = null;
        this.rejectAllPending(new Error(message));
        if (!wasExplicit) {
          for (const listener of this.disconnectListeners) {
            listener(message);
          }
        }
      });
    });
  }

  get isConnected(): boolean {
    return this.socket !== null;
  }

  call<T = unknown>(method: string, params: Record<string, unknown> = {}): Promise<T> {
    if (!this.socket) {
      return Promise.reject(new Error('Not connected to daemon.'));
    }

    const id = this.nextId++;
    const payload = JSON.stringify({
      jsonrpc: '2.0',
      id,
      method,
      params
    });

    return new Promise<T>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`RPC request "${method}" timed out after ${this.requestTimeoutMs} ms.`));
      }, this.requestTimeoutMs);

      this.pending.set(id, {
        resolve: resolve as (value: unknown) => void,
        reject,
        timer
      });

      try {
        this.socket!.send(payload);
      } catch (err) {
        clearTimeout(timer);
        this.pending.delete(id);
        reject(err instanceof Error ? err : new Error(String(err)));
      }
    });
  }

  onEvent(listener: (event: DaemonEvent) => void): () => void {
    this.eventListeners.add(listener);
    return () => {
      this.eventListeners.delete(listener);
    };
  }

  onDisconnect(listener: (reason: string) => void): () => void {
    this.disconnectListeners.add(listener);
    return () => {
      this.disconnectListeners.delete(listener);
    };
  }

  close(): void {
    this.closingExplicitly = true;
    const active = this.socket;
    this.socket = null;
    this.rejectAllPending(new Error('Disconnected from daemon.'));
    if (active) {
      try {
        active.close(1000, 'client disconnect');
      } catch {
        // Best-effort shutdown
      }
    }
  }

  private rejectAllPending(err: Error): void {
    for (const [id, entry] of this.pending.entries()) {
      clearTimeout(entry.timer);
      this.pending.delete(id);
      entry.reject(err);
    }
  }

  private handleRawFrame(raw: string): void {
    let parsed: Record<string, unknown>;
    try {
      parsed = JSON.parse(raw) as Record<string, unknown>;
    } catch {
      return;
    }

    if (typeof parsed.id === 'number' && !('method' in parsed)) {
      const entry = this.pending.get(parsed.id);
      if (!entry) {
        return;
      }
      clearTimeout(entry.timer);
      this.pending.delete(parsed.id);

      if (parsed.error && typeof parsed.error === 'object') {
        const errObj = parsed.error as { code?: unknown; message?: unknown; data?: unknown };
        const code = typeof errObj.code === 'number' ? errObj.code : -32603;
        const message = typeof errObj.message === 'string' ? errObj.message : 'Unknown RPC error';
        entry.reject(new JsonRpcClientError(code, message, errObj.data));
        return;
      }

      entry.resolve(parsed.result);
      return;
    }

    if (typeof parsed.method === 'string' && parsed.params && typeof parsed.params === 'object') {
      const event = parseDaemonEvent(parsed.method, parsed.params as Record<string, unknown>);
      if (event) {
        for (const listener of this.eventListeners) {
          listener(event);
        }
      }
    }
  }
}

export function parseDaemonEvent(method: string, params: Record<string, unknown>): DaemonEvent | null {
  switch (method) {
    case 'event.message.received': {
      // JsonRpcRouter emits Message fields directly as params; also accept nested { message } per spec §7.
      const candidate =
        params.message && typeof params.message === 'object'
          ? (params.message as MessageDto)
          : (params as unknown as MessageDto);
      return { event: 'message.received', payload: candidate };
    }
    case 'event.message.deliveryStateChanged':
      return {
        event: 'message.deliveryStateChanged',
        payload: {
          messageId: String(params.messageId),
          state: String(params.state) as DeliveryState,
          failureReason: typeof params.failureReason === 'string' ? params.failureReason : undefined
        }
      };
    case 'event.file.offerReceived':
      return {
        event: 'file.offerReceived',
        payload: {
          transferId: String(params.transferId),
          senderPeerId: String(params.senderPeerId),
          fileName: String(params.fileName),
          fileSize: Number(params.fileSize)
        }
      };
    case 'event.transfer.progress':
      return {
        event: 'transfer.progress',
        payload: {
          transferId: String(params.transferId),
          chunksReceived: Number(params.chunksReceived),
          totalChunks: Number(params.totalChunks),
          state: String(params.state) as TransferState
        }
      };
    case 'event.network.statusChanged':
      return {
        event: 'network.statusChanged',
        payload: params as unknown as NetworkStatusDto
      };
    case 'event.message.unreadable':
      return { event: 'message.unreadable', payload: { peerId: String(params.peerId ?? '') } };
    case 'event.security.identityChanged':
      return {
        event: 'security.identityChanged',
        payload: {
          peerId: String(params.peerId ?? ''),
          direction: typeof params.direction === 'string' ? params.direction : 'UNKNOWN'
        }
      };
    default:
      return null;
  }
}
