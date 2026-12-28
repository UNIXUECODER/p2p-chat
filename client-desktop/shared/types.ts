export type DeliveryState = 'SENDING' | 'FAILED' | 'SENT' | 'DELIVERED' | 'READ';

export type TransferState =
  | 'OFFERED'
  | 'ACCEPTED'
  | 'IN_PROGRESS'
  | 'PAUSED'
  | 'COMPLETED'
  | 'FAILED'
  | 'CANCELLED';

export type DaemonLifecycleState = 'UNINITIALIZED' | 'LOCKED' | 'READY';

export type RelayLifecycleState =
  | 'UNINITIALIZED'
  | 'LOCKED'
  | 'NONE_CONFIGURED'
  | 'CONNECTING'
  | 'CONNECTED'
  | 'FAILED_OVER';

export interface IdentityDto {
  peerId: string;
  displayName: string;
  handle?: string | null;
  identityPublicKey: string;
  createdAt: number;
}

export interface InviteInfoDto {
  inviteCode: string;
  deepLink: string;
  handle: string | null;
  handleLink: string | null;
}

export interface VaultStatusDto {
  state: DaemonLifecycleState;
  locked: boolean;
  passphraseProtected: boolean;
}

export interface HandleResolveDto {
  found: boolean;
  handle: string;
  peerId?: string;
  displayName?: string | null;
  relayMultiaddr?: string | null;
}

export interface BlockedPeerDto {
  peerId: string;
  reason: string | null;
  blockedAt: number;
}

export interface ResetSessionResponseDto {
  peerId: string;
  sessionReset: boolean;
  routeRefreshed: boolean;
  rescheduledOutboxCount: number;
}

export interface ContactDto {
  peerId: string;
  displayName: string | null;
  handle?: string | null;
  verified: boolean;
  addedAt: number;
  /** False for someone who contacted the user and has not been accepted. */
  accepted?: boolean;
}

export interface ContactAddResponseDto extends ContactDto {
  conversationId?: string;
  warnings?: string[];
}

export interface SafetyNumberDto {
  peerId: string;
  verified: boolean;
  signalIdentityBound: boolean;
  safetyNumber: string;
  groups: string[];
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
  replyToMessageId?: string | null;
  createdAt?: number;
  failureReason?: string;
}

export interface MessagesHistoryPageDto {
  messages: MessageDto[];
  nextBefore: string | null;
}

export interface SendMessageResponseDto {
  messageId: string;
  state: DeliveryState;
  failureReason?: string;
}

export interface SendFileResponseDto {
  transferId: string;
  failureReason?: string;
}

export interface NetworkStatusDto {
  state?: DaemonLifecycleState;
  peerId: string | null;
  displayName: string | null;
  listenAddresses: string[];
  relayConnected: boolean;
  connectedPeerCount: number;
  relayState?: RelayLifecycleState | string;
  activeRelay?: string | null;
  lastDiscoveryPublishAt?: number | null;
}

export interface ConnectedPeerDto {
  peerId: string;
  displayName: string | null;
  lastSeen: number;
  hasSession: boolean;
  pathStatus?: 'DIRECT' | 'RELAYED' | 'UNKNOWN' | 'UNREACHABLE' | string;
  connected?: boolean;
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
  fileSize?: number;
  chunksReceived: number;
  totalChunks: number;
  state: TransferState;
  startedAt: number;
  failureReason?: string;
}

export interface PersistedFileTransferDto {
  transferId: string;
  conversationId: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
  chunkSize: number;
  totalChunks: number;
  chunksReceived: number;
  state: TransferState;
  direction: 'INCOMING' | 'OUTGOING' | string;
  peerId: string | null;
  localPath: string | null;
  createdAt: number;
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
  managedDaemon?: boolean;
}

export type DaemonEvent =
  | { event: 'message.received'; payload: MessageDto }
  | {
      event: 'message.deliveryStateChanged';
      payload: { messageId: string; state: DeliveryState; failureReason?: string };
    }
  | {
      event: 'file.offerReceived';
      payload: { transferId: string; senderPeerId: string; fileName: string; fileSize: number };
    }
  | {
      event: 'transfer.progress';
      payload: {
        transferId: string;
        chunksReceived: number;
        totalChunks: number;
        state: TransferState;
      };
    }
  | { event: 'network.statusChanged'; payload: NetworkStatusDto }
  | { event: 'message.unreadable'; payload: { peerId: string } }
  | {
      event: 'security.identityChanged';
      payload: { peerId: string; direction: string };
    };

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
  getDroppedFilePath: (file: File) => string | null;
  openPath: (targetPath: string) => Promise<string | null>;
  showItemInFolder: (targetPath: string) => Promise<void>;
  copyText: (text: string) => Promise<void>;
  onConnectionStatus: (listener: (status: ConnectionStatus) => void) => () => void;
  onDaemonEvent: (listener: (event: DaemonEvent) => void) => () => void;
}
