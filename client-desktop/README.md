# P2P Chat Desktop UI (`client-desktop`)

Electron + React + TypeScript desktop frontend for `:node-daemon` (`ws://127.0.0.1:<port>/v1?token=...`), featuring a zero-config Hybrid Dark UI (`@username` onboarding/lookup, vault passphrase lock/unlock, grouped bubbles, quoted replies, inline resumable file cards, contact rename, safety numbers, and peer blocklist).

## Security & Architecture Notes
- **Auto-supervised daemon (`electron/daemonSupervisor.ts`):** On launch, attaches to a healthy already-running daemon for the target `dataDir`/`rpcPort`, or spawns `:node-daemon` automatically in the background. Packaged builds run the bundled trimmed `jlink` JRE 21 runtime (no pre-installed Java or Node required); dev runs auto-discover JDK 21 even when `PATH` / `JAVA_HOME` points to an older Java (such as JDK 17). Defaults to `DEFAULT_PUBLIC_RELAY` (`electron/config.ts`) unless overridden by `P2PCHAT_RELAY` or `<dataDir>/config.json`.
- **Main-process WebSocket isolation:** `electron/rpcClient.ts` + `electron/wsAdapter.ts` connect from Node.js without sending a browser `Origin` header, matching `HandshakeAuthHandler`'s non-browser client rule and keeping the `<dataDir>/rpc-token` secret out of the React renderer (`contextIsolation: true`, `nodeIntegration: false`, `sandbox: true`).

## Scripts
```powershell
cd client-desktop
npm install
npm start            # Build & launch Electron (auto-starts background node-daemon)
npm run dev          # Hot-reload Electron window (default: 127.0.0.1:9400, ~/.p2p-chat)
npm test             # Vitest unit tests
npm run typecheck    # Type-check renderer + electron main/preload
npm run build        # Production Vite + tsc build
npm run stage:daemon # Build :node-daemon:installDist + trimmed jlink JRE 21 + smoke test
npm run dist:win     # Stage daemon and build release/P2P Chat 0.1.0.exe + Setup installer
```

## Environment Overrides & Multi-Profile Local Testing
- `P2PCHAT_DATA_DIR`: Profile data directory (default: `~/.p2p-chat`).
- `P2PCHAT_RPC_PORT`: Loopback JSON-RPC port (default: `9400`).
- `P2PCHAT_RELAY`: Override relay multiaddr(s) (comma-separated, or `none` / `direct` for direct-only mode).
- `P2PCHAT_NO_AUTO_DAEMON=1`: Disable automatic daemon startup when connecting to an externally managed daemon.

### Running a Second Local Profile (PowerShell)
> PowerShell consumes bare `--` passed to `npm`, so set environment variables or invoke `node scripts/dev.mjs` directly:
```powershell
cd client-desktop
$env:P2PCHAT_DATA_DIR = "C:/p2p/profile-b"
$env:P2PCHAT_RPC_PORT = "9402"
npm start
```

Or with manual daemons and hot reload:
```powershell
cd client-desktop
node scripts/dev.mjs --rpc-port=9401 --data-dir=C:/p2p/a
node scripts/dev.mjs --rpc-port=9402 --data-dir=C:/p2p/b
```
