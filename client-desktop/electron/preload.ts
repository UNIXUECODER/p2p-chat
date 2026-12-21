import { contextBridge, ipcRenderer, webUtils } from 'electron';
import type {
  ConnectionStatus,
  DaemonConnectionProfile,
  DaemonEvent,
  P2pBridgeApi,
  SaveFileResult,
  SelectedFileResult
} from '../shared/types';

type IpcRpcEnvelope =
  | { ok: true; result: unknown }
  | { ok: false; code?: number; message: string };

const bridge: P2pBridgeApi = {
  getConnectionStatus: () => ipcRenderer.invoke('p2p:getConnectionStatus') as Promise<ConnectionStatus>,
  connect: (profile: Partial<DaemonConnectionProfile>) =>
    ipcRenderer.invoke('p2p:connect', profile) as Promise<ConnectionStatus>,
  disconnect: () => ipcRenderer.invoke('p2p:disconnect') as Promise<ConnectionStatus>,
  async callRpc<T = unknown>(method: string, params: Record<string, unknown> = {}): Promise<T> {
    const response = (await ipcRenderer.invoke('p2p:callRpc', method, params)) as IpcRpcEnvelope;
    if (!response.ok) {
      const msg = response.message?.trim() || 'RPC request failed';
      throw new Error(response.code !== undefined ? `${msg} (code ${response.code})` : msg);
    }
    return response.result as T;
  },
  pickFileToSend: () => ipcRenderer.invoke('p2p:pickFileToSend') as Promise<SelectedFileResult>,
  pickSaveDestination: (defaultFileName: string) =>
    ipcRenderer.invoke('p2p:pickSaveDestination', defaultFileName) as Promise<SaveFileResult>,
  getDroppedFilePath: (file: File) => {
    try {
      if (typeof webUtils?.getPathForFile === 'function') {
        const resolved = webUtils.getPathForFile(file);
        return resolved ? resolved : null;
      }
      const legacy = (file as File & { path?: string }).path;
      return legacy ? legacy : null;
    } catch {
      return null;
    }
  },
  openPath: (targetPath: string) => ipcRenderer.invoke('p2p:openPath', targetPath) as Promise<string | null>,
  showItemInFolder: (targetPath: string) =>
    ipcRenderer.invoke('p2p:showItemInFolder', targetPath) as Promise<void>,
  copyText: (text: string) => ipcRenderer.invoke('p2p:copyText', text) as Promise<void>,
  onConnectionStatus: (listener: (status: ConnectionStatus) => void) => {
    const wrapped = (_event: Electron.IpcRendererEvent, status: ConnectionStatus) => listener(status);
    ipcRenderer.on('p2p:connectionStatus', wrapped);
    return () => ipcRenderer.removeListener('p2p:connectionStatus', wrapped);
  },
  onDaemonEvent: (listener: (event: DaemonEvent) => void) => {
    const wrapped = (_event: Electron.IpcRendererEvent, daemonEvent: DaemonEvent) => listener(daemonEvent);
    ipcRenderer.on('p2p:daemonEvent', wrapped);
    return () => ipcRenderer.removeListener('p2p:daemonEvent', wrapped);
  }
};

contextBridge.exposeInMainWorld('p2pBridge', bridge);
