import { app, BrowserWindow, clipboard, dialog, ipcMain } from 'electron';
import * as path from 'node:path';
import type {
  ConnectionStatus,
  DaemonConnectionProfile,
  DaemonEvent,
  SaveFileResult,
  SelectedFileResult
} from '../shared/types';
import { defaultProfile, resolveAuthToken } from './config';
import { DaemonRpcClient, JsonRpcClientError } from './rpcClient';
import { createNodeWebSocketFactory } from './wsAdapter';

let mainWindow: BrowserWindow | null = null;
const initialProfile = defaultProfile(process.env, process.argv);
// Isolate Chromium's userData/GPU cache per RPC port so running multiple Electron windows
// side-by-side on Windows (--rpc-port=9401 and --rpc-port=9402) avoids cache lock errors.
app.setPath('userData', path.join(app.getPath('userData'), `profile-${initialProfile.rpcPort}`));

let currentStatus: ConnectionStatus = {
  phase: 'disconnected',
  profile: initialProfile,
  error: null
};

const rpcClient = new DaemonRpcClient(createNodeWebSocketFactory);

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
});

async function connectToDaemon(overrides?: Partial<DaemonConnectionProfile>): Promise<ConnectionStatus> {
  const merged: DaemonConnectionProfile = {
    host: overrides?.host?.trim() || currentStatus.profile.host || '127.0.0.1',
    rpcPort: overrides?.rpcPort ?? currentStatus.profile.rpcPort,
    dataDir: overrides?.dataDir?.trim() || currentStatus.profile.dataDir,
    tokenFile: overrides?.tokenFile !== undefined ? overrides.tokenFile : currentStatus.profile.tokenFile,
    token: overrides?.token !== undefined ? overrides.token : currentStatus.profile.token
  };

  emitStatus({ phase: 'connecting', profile: merged, error: null });

  try {
    const token = await resolveAuthToken(merged);
    const wsUrl = `ws://${merged.host}:${merged.rpcPort}/v1?token=${encodeURIComponent(token)}`;
    await rpcClient.connect(wsUrl);
    emitStatus({ phase: 'connected', profile: merged, error: null });
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    emitStatus({ phase: 'error', profile: merged, error: message });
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

app.on('window-all-closed', () => {
  rpcClient.close();
  if (process.platform !== 'darwin') {
    app.quit();
  }
});
