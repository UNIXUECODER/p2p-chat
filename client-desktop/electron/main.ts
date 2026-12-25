import { app, BrowserWindow, clipboard, dialog, ipcMain, shell } from 'electron';
import * as path from 'node:path';
import type {
  ConnectionStatus,
  DaemonConnectionProfile,
  DaemonEvent,
  SaveFileResult,
  SelectedFileResult
} from '../shared/types';
import { defaultProfile, resolveAuthToken } from './config';
import { DaemonSupervisor } from './daemonSupervisor';
import { DaemonRpcClient, JsonRpcClientError } from './rpcClient';
import { createNodeWebSocketFactory } from './wsAdapter';

let mainWindow: BrowserWindow | null = null;
const initialProfile = defaultProfile(process.env, process.argv);
const daemonSupervisor = new DaemonSupervisor({
  isPackaged: app.isPackaged,
  resourcesPath: process.resourcesPath,
  repoRootDir: path.resolve(__dirname, '..', '..', '..')
});
// Isolate Chromium's userData/GPU cache per RPC port so running multiple Electron windows
// side-by-side on Windows (--rpc-port=9401 and --rpc-port=9402) avoids cache lock errors.
app.setPath('userData', path.join(app.getPath('userData'), `profile-${initialProfile.rpcPort}`));

let currentStatus: ConnectionStatus = {
  phase: 'disconnected',
  profile: initialProfile,
  error: null
};

const rpcClient = new DaemonRpcClient(createNodeWebSocketFactory);
const RECONNECT_DELAYS_MS = [1500, 3000, 5000];
let autoReconnectEnabled = true;
let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
let reconnectAttempt = 0;
let connectInFlight = false;

function clearReconnectTimer(): void {
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
}

function scheduleReconnect(): void {
  if (!autoReconnectEnabled || rpcClient.isConnected || connectInFlight || reconnectTimer !== null) {
    return;
  }
  const delay = RECONNECT_DELAYS_MS[Math.min(reconnectAttempt, RECONNECT_DELAYS_MS.length - 1)];
  reconnectAttempt += 1;
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    void connectToDaemon(undefined, true);
  }, delay);
}

function emitStatus(next: ConnectionStatus): void {
  currentStatus = next;
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send('p2p:connectionStatus', next);
  }
}

function emitDaemonEvent(event: DaemonEvent): void {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.webContents.send('p2p:daemonEvent', event);
  }
}

rpcClient.onEvent((event) => {
  emitDaemonEvent(event);
});

rpcClient.onDisconnect((reason) => {
  emitStatus({
    phase: 'disconnected',
    profile: currentStatus.profile,
    error: reason
  });
  if (autoReconnectEnabled) {
    scheduleReconnect();
  }
});

async function connectToDaemon(
  overrides?: Partial<DaemonConnectionProfile>,
  isAutoRetry = false
): Promise<ConnectionStatus> {
  clearReconnectTimer();
  if (!isAutoRetry) {
    autoReconnectEnabled = true;
    reconnectAttempt = 0;
  }

  const merged: DaemonConnectionProfile = {
    host: overrides?.host?.trim() || currentStatus.profile.host || '127.0.0.1',
    rpcPort: overrides?.rpcPort ?? currentStatus.profile.rpcPort,
    dataDir: overrides?.dataDir?.trim() || currentStatus.profile.dataDir,
    tokenFile: overrides?.tokenFile !== undefined ? overrides.tokenFile : currentStatus.profile.tokenFile,
    token: overrides?.token !== undefined ? overrides.token : currentStatus.profile.token
  };

  emitStatus({ phase: 'connecting', profile: merged, error: null });
  connectInFlight = true;

  try {
    const ensured = await daemonSupervisor.ensureRunning(merged);
    const activeProfile = ensured.profile;
    const token = await resolveAuthToken(activeProfile);
    const wsUrl = `ws://${activeProfile.host}:${activeProfile.rpcPort}/v1?token=${encodeURIComponent(token)}`;
    await rpcClient.connect(wsUrl);
    reconnectAttempt = 0;
    emitStatus({
      phase: 'connected',
      profile: activeProfile,
      error: null,
      managedDaemon: ensured.managed
    });
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    emitStatus({ phase: 'error', profile: merged, error: message });
    if (autoReconnectEnabled) {
      scheduleReconnect();
    }
  } finally {
    connectInFlight = false;
  }

  return currentStatus;
}

function createWindow(): void {
  mainWindow = new BrowserWindow({
    width: 1180,
    height: 780,
    minWidth: 860,
    minHeight: 580,
    title: 'P2P Chat',
    backgroundColor: '#0e1116',
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true
    }
  });

  mainWindow.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));

  const devUrl = process.env.VITE_DEV_SERVER_URL;
  if (devUrl) {
    void mainWindow.loadURL(devUrl);
  } else {
    void mainWindow.loadFile(path.join(app.getAppPath(), 'dist', 'index.html'));
  }

  mainWindow.on('closed', () => {
    mainWindow = null;
  });
}

function registerIpcHandlers(): void {
  ipcMain.handle('p2p:getConnectionStatus', () => currentStatus);

  ipcMain.handle('p2p:connect', async (_event, profile: Partial<DaemonConnectionProfile>) => {
    return connectToDaemon(profile);
  });

  ipcMain.handle('p2p:disconnect', () => {
    autoReconnectEnabled = false;
    clearReconnectTimer();
    rpcClient.close();
    emitStatus({
      phase: 'disconnected',
      profile: currentStatus.profile,
      error: null
    });
    return currentStatus;
  });

  ipcMain.handle('p2p:callRpc', async (_event, method: string, params: Record<string, unknown> = {}) => {
    try {
      const result = await rpcClient.call(method, params);
      return { ok: true, result };
    } catch (err) {
      if (err instanceof JsonRpcClientError) {
        return { ok: false, code: err.code, message: err.message };
      }
      return {
        ok: false,
        message: err instanceof Error ? err.message : String(err)
      };
    }
  });

  ipcMain.handle('p2p:pickFileToSend', async (): Promise<SelectedFileResult> => {
    const dialogOpts: Electron.OpenDialogOptions = {
      title: 'Choose file to send',
      properties: ['openFile']
    };
    const result = mainWindow
      ? await dialog.showOpenDialog(mainWindow, dialogOpts)
      : await dialog.showOpenDialog(dialogOpts);
    if (result.canceled || result.filePaths.length === 0) {
      return { canceled: true };
    }
    const filePath = result.filePaths[0];
    return {
      canceled: false,
      filePath,
      fileName: path.basename(filePath)
    };
  });

  ipcMain.handle('p2p:pickSaveDestination', async (_event, defaultFileName: string): Promise<SaveFileResult> => {
    const safeName = path.basename(defaultFileName || 'download.bin');
    const dialogOpts: Electron.SaveDialogOptions = {
      title: 'Save incoming file as',
      defaultPath: safeName
    };
    const result = mainWindow
      ? await dialog.showSaveDialog(mainWindow, dialogOpts)
      : await dialog.showSaveDialog(dialogOpts);
    if (result.canceled || !result.filePath) {
      return { canceled: true };
    }
    return {
      canceled: false,
      filePath: result.filePath
    };
  });

  ipcMain.handle('p2p:openPath', async (_event, targetPath: string): Promise<string | null> => {
    if (!targetPath) {
      return 'Missing file path';
    }
    const err = await shell.openPath(targetPath);
    return err ? err : null;
  });

  ipcMain.handle('p2p:showItemInFolder', (_event, targetPath: string): void => {
    if (targetPath) {
      shell.showItemInFolder(targetPath);
    }
  });

  ipcMain.handle('p2p:copyText', (_event, text: string) => {
    clipboard.writeText(text);
  });
}

void app.whenReady().then(() => {
  registerIpcHandlers();
  createWindow();
  void connectToDaemon();

  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) {
      createWindow();
    }
  });
});

app.on('before-quit', () => {
  void daemonSupervisor.stop();
});

app.on('window-all-closed', () => {
  autoReconnectEnabled = false;
  clearReconnectTimer();
  rpcClient.close();
  if (process.platform !== 'darwin') {
    app.quit();
  }
});
