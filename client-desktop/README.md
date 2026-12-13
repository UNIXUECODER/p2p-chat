# P2P Chat Desktop UI (`client-desktop`)

Electron + React + TypeScript desktop frontend for `:node-daemon` (`ws://127.0.0.1:<port>/v1?token=...`).

## Security & Architecture Notes
- **Main-process WebSocket client:** `electron/rpcClient.ts` + `electron/wsAdapter.ts` connect from Node.js without sending a browser `Origin` header, matching `HandshakeAuthHandler`'s non-browser client rule and keeping the `<dataDir>/rpc-token` secret out of the React renderer (`contextIsolation: true`, `nodeIntegration: false`, `sandbox: true`).
- **Two-window local testing:** Launch two daemons + two Electron windows on separate `--rpc-port` and `--data-dir` arguments.

## Scripts
```powershell
cd client-desktop
npm install
npm test          # Vitest unit tests
npm run typecheck # Type-check renderer + electron main/preload
npm run build     # Production Vite + tsc build
npm run dev       # Hot-reload Electron window (default: 127.0.0.1:9400, ~/.p2p-chat)
```

### Dual-Window Testing Against Two Local Daemons
Terminal 1 (Relay):
```powershell
./gradlew :relay-server:run
```

Terminal 2 & 3 (Daemons A and B):
```powershell
./gradlew :node-daemon:runDaemon -Pdaemonargs="--data-dir C:/p2p/a --listen-port 9301 --rpc-port 9401 --relay <relay>"
./gradlew :node-daemon:runDaemon -Pdaemonargs="--data-dir C:/p2p/b --listen-port 9302 --rpc-port 9402 --relay <relay>"
```

Terminal 4 & 5 (Desktop UI A and B):
> Note: PowerShell consumes bare `--`, so invoke `node scripts/dev.mjs` directly (or quote `'--'` with `npm run dev`).
```powershell
cd client-desktop
node scripts/dev.mjs --rpc-port=9401 --data-dir=C:/p2p/a
node scripts/dev.mjs --rpc-port=9402 --data-dir=C:/p2p/b
```
