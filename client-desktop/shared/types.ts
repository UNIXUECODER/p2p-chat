export type DeliveryState = 'SENDING' | 'FAILED' | 'SENT' | 'DELIVERED' | 'READ';

export type TransferState = 'OFFERED' | 'IN_PROGRESS' | 'COMPLETED' | 'FAILED' | 'CANCELLED';

export interface IdentityDto {
  peerId: string;
  displayName: string;
  identityPublicKey: string;
  createdAt: number;
}

export interface ContactDto {
  peerId: string;
  displayName: string | null;
  verified: boolean;
  addedAt: number;
}

export interface ConversationDto {
  conversationId: string;
  type: 'DIRECT' | 'GROUP' | string;
  name: string | null;
  createdAt: number;
}

export interface MessageDto {
  messageId: string;
  conversationId: string;
  senderPeerId: string;
  senderDeviceId: string;
  hlcTimestamp: string;
  contentType: string;
  content: string;
  state: DeliveryState;
}

export interface NetworkStatusDto {
  peerId: string;
  displayName: string | null;
  listenAddresses: string[];
  relayConnected: boolean;
  connectedPeerCount: number;
}

export interface ConnectedPeerDto {
  peerId: string;
  displayName: string | null;
  lastSeen: number;
  hasSession: boolean;
}

export interface FileOfferDto {
  transferId: string;
  senderPeerId: string;
  fileName: string;
  fileSize: number;
  conversationId: string;
  receivedAt: number;
  chunksReceived: number;
  totalChunks: number;
  state: TransferState;
  savePath?: string;
}

export interface OutgoingTransferDto {
  transferId: string;
  conversationId: string;
  fileName: string;
  filePath: string;
  chunksReceived: number;
  totalChunks: number;
  state: TransferState;
  startedAt: number;
}

export interface DaemonConnectionProfile {
  host: string;
  rpcPort: number;
  dataDir: string;
  tokenFile?: string;
  token?: string;
}

export type ConnectionPhase = 'disconnected' | 'connecting' | 'connected' | 'error';

export interface ConnectionStatus {
  phase: ConnectionPhase;
  profile: DaemonConnectionProfile;
  error: string | null;
}

export type DaemonEvent =
  | { event: 'message.received'; payload: MessageDto }
  | { event: 'message.deliveryStateChanged'; payload: { messageId: string; state: DeliveryState } }
  | { event: 'file.offerReceived'; payload: { transferId: string; senderPeerId: string; fileName: string; fileSize: number } }
  | { event: 'transfer.progress'; payload: { transferId: string; chunksReceived: number; totalChunks: number; state: TransferState } }
  | { event: 'network.statusChanged'; payload: NetworkStatusDto };

export interface SelectedFileResult {
  canceled: boolean;
  filePath?: string;
  fileName?: string;
}

export interface SaveFileResult {
  canceled: boolean;
  filePath?: string;
}

export interface P2pBridgeApi {
  getConnectionStatus: () => Promise<ConnectionStatus>;
  connect: (profile: Partial<DaemonConnectionProfile>) => Promise<ConnectionStatus>;
  disconnect: () => Promise<ConnectionStatus>;
  callRpc: <T = unknown>(method: string, params?: Record<string, unknown>) => Promise<T>;
  pickFileToSend: () => Promise<SelectedFileResult>;
  pickSaveDestination: (defaultFileName: string) => Promise<SaveFileResult>;
  copyText: (text: string) => Promise<void>;
  onConnectionStatus: (listener: (status: ConnectionStatus) => void) => () => void;
  onDaemonEvent: (listener: (event: DaemonEvent) => void) => () => void;
}
