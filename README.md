# P2P Chat

Decentralized, post-quantum end-to-end encrypted 1:1 messaging and resumable file transfer built on **libp2p**, **Signal Protocol (PQXDH + Double Ratchet)**, **SQLite**, and a local **JSON-RPC 2.0 WebSocket daemon** with an **Electron + React + TypeScript** desktop client.

---

## Architecture & Module Map

| Module | Responsibility |
| --- | --- |
| `core-model` | Zero-dependency domain primitives (`PeerId`, `DeviceId`, `ConversationIds`), DR-7 TLV `WireExtensions`, cross-platform owner-only `SecureFileIO` (POSIX `0600` + Windows NTFS DACLs), and `KeyVaultCipher` / `VaultKeyManager` (`P2PV` v1 AES-256-GCM at-rest key vault). |
| `core-identity` | Persistent Ed25519 node identity (`identity.pub`, `identity.meta`, and AES-256-GCM encrypted `identity.key`). |
| `core-crypto` | Signal Protocol (`libsignal-client` 0.94.0: X25519 + ML-KEM-1024 PQXDH & Double Ratchet), `PreKeyBundlePoolCodec` (20-OPK pool), and AES-256-GCM encrypted `SignalIdentityVault`. |
| `core-discovery` | Ed25519-signed `DiscoveryRecordCodec` (`0x04`) with monotonic sequence numbers, identity-binding proofs (`Ed25519RecordKeys`), and signed DR-7 `@handle` / display-name extensions (`DiscoveryHandles`). |
| `core-messaging` | `HybridLogicalClock` (drift & counter-overflow hardened) and binary codecs for chat messages (including encrypted DR-7 sender profile extensions: `0x0001` handle, `0x0002` display name), reply quotes, delivery/read receipts, and capability/identity-binding handshakes. |
| `core-filetransfer` | Chunked SHA-256 verified file transfers with per-chunk AES-256-GCM authenticated encryption (`ChunkCipher`) and binary wire codecs. |
| `core-network` | `jvm-libp2p` Noise-authenticated TCP host, `/dns4/`, `/dns6/`, `/dns/` multiaddr pre-resolution, direct-first `ConnectionStrategy` with `PeerPathTracker` backoff, persistent home `RelaySession` with keepalive/reconnect, and bounded LRU `ForeignRelayPool` for cross-relay outbound delivery. |
| `core-storage` | Single-connection lock-leased `SqliteDatabase` (WAL mode, owner-only ACLs) with versioned SQL migrations (`V001`–`V009`) for contacts (including verified `@handle`s), conversations, messages, outbox retries, Signal state, file chunk bitmaps, and blocked peers. |
| `relay-server` | Untrusted, zero-plaintext store-and-forward relay (`SqliteRelaySpool` with `ACK`/`STORED` durability) and SQLite-persisted signed `DiscoveryRegistry` (`relay-discovery.sqlite` via `SqliteDiscoveryRecordStore`, rate-limited, TTL-capped with clock-skew tolerance, `@handle`-indexed, surviving container restarts/rebuilds). Containerized via `Dockerfile` & `docker-compose.yml`. |
| `node-daemon` | Production composition root (`DaemonMain`), lifecycle state machine (`UNINITIALIZED` / `LOCKED` / `READY`), `SessionManager`, `OutboxWorker`, `PreKeyManager`, `RelayManager`, `DiscoveryClient.publishAndVerify` (same-stream FIFO read-after-write verification), `P2PCHAT_RELAY` environment override, and loopback WebSocket JSON-RPC v1 server. |
| `client-desktop` | Electron + React + TypeScript desktop app with Hybrid Dark zero-config `@username` UX, `DaemonSupervisor` (auto-starting & supervising `node-daemon` with automatic JDK 21 discovery), and self-contained Windows `.exe` packaging (`electron-builder` + trimmed `jlink` JDK 21 runtime requiring no pre-installed Java or Node). |
| `tools-demos` | Historical M0–M6f standalone proof-of-concept and protocol harness entry points, isolated from the production daemon distribution. |

> Historical milestone-by-milestone engineering notes are preserved in [`docs/history/milestone-journal.md`](docs/history/milestone-journal.md).

---

## Security & Trust Model

1. **Post-Quantum End-to-End Encryption:** Every 1:1 session uses `libsignal-client` **PQXDH** (Curve25519 + Kyber-1024) and the **Double Ratchet**. Relays never possess session keys, file keys, or plaintext metadata.
2. **Cryptographic Network-to-Signal Identity Binding (F-5 / DR-4):** Inbound TOFU sessions start *provisional* inside `InboundIdentityQuarantine` until an Ed25519 signature under the sender's libp2p `PeerId` key proves ownership of their Signal `IdentityKey`.
3. **Signed Human `@handle` Discovery:** Human handles (`@alice`) and display names are embedded as DR-7 `WireExtensions` *inside* the Ed25519-signed byte region of `DiscoveryRecordCodec`. Clients verify both the derived `PeerId` and the signed `EXTENSION_HANDLE`, preventing relay handle-substitution attacks.
4. **At-Rest Key Vault & OS File Permissions:** `identity.key` and `signal-identity.key` are encrypted at rest with `AES-256-GCM` (`P2PV` v1 envelope + purpose AAD) under `vault.master`, optionally wrapped with `PBKDF2-HMAC-SHA256` (600,000 iterations) user passphrases (`LOCKED` boot lifecycle). Secret files and SQLite databases enforce POSIX `0600` on Linux/macOS and explicit owner-only NTFS `AclFileAttributeView` DACLs on Windows.
5. **Pre-Decrypt Peer Blocklist & SSRF Protection:** Blocked peers (`contacts.block`) are dropped *before* Signal decryption so attackers cannot drain one-time pre-keys. `DialPolicy` enforces strict SSRF filtering on peer-supplied multiaddrs.
6. **Out-of-Band Safety Numbers & Explicit Session Reset:** `SafetyNumberGenerator` computes symmetric 60-digit (5,200-round SHA-512) safety numbers; `UntrustedIdentityException` holds outbound traffic and emits `event.security.identityChanged` until explicit `contacts.resetSession`.

---

## Quickstart

### Prerequisites
- **JDK 21** (e.g. Eclipse Temurin 21) — *for building from source only; end users running the packaged Windows `.exe` need neither JDK nor Node.*
- **Node.js 20+** & **npm** — *for building `client-desktop` from source*
- **Docker** (optional, for deploying `relay-server`)

### 1. Build & Verify Everything

```powershell
# Run the full multi-module Java test suite
.\gradlew.bat test --no-daemon

# Run desktop client typecheck, unit tests, and bundle build
npm --prefix client-desktop install
npm --prefix client-desktop run typecheck
npm --prefix client-desktop test
npm --prefix client-desktop run build
```

### 2. Launch Zero-Config Desktop App (or Build Standalone Windows `.exe`)

```powershell
# Starts the desktop app and automatically supervises node-daemon connected to the default public relay
npm --prefix client-desktop start

# Stage bundled daemon + trimmed jlink JRE 21 and build standalone Windows portable + NSIS installers
npm --prefix client-desktop run dist:win
```

Packaged outputs are written to `client-desktop/release/` (`P2P Chat 0.1.0.exe` portable and `P2P Chat Setup 0.1.0.exe` installer).

### 3. Deploy a Cross-Network Relay Server

See [`docs/relay-deployment.md`](docs/relay-deployment.md) for cloud VM / firewall instructions. With Docker Compose:

```bash
P2PCHAT_RELAY_PUBLIC_HOST=203.0.113.10 docker compose up -d --build
docker compose logs relay-server
```

Copy the announced multiaddr (`/ip4/203.0.113.10/tcp/9100/p2p/12D3KooW...`) printed in the startup banner.

### 4. Run the Node Daemon Manually (CLI / Headless)

See [`docs/daemon-quickstart.md`](docs/daemon-quickstart.md) for full configuration details:

```powershell
.\gradlew.bat :node-daemon:runDaemon -Pdaemonargs="--data-dir C:/p2p/alice --listen-port 9301 --rpc-port 9401 --relay /ip4/203.0.113.10/tcp/9100/p2p/12D3KooW..."
```

---

## JSON-RPC 2.0 v1 Surface (`ws://127.0.0.1:<rpcPort>/v1?token=<hex>`)

- **Lifecycle & Vault:** `network.status`, `network.connectedPeers`, `vault.status`, `vault.unlock`, `vault.setPassphrase`, plus unauthenticated HTTP `GET /health`.
- **Identity & Handles:** `identity.create` (`{ displayName, passphrase? }`), `identity.get`, `identity.setHandle` (`{ handle }` — awaits synchronous read-after-write relay verification and rolls back on failure), `identity.inviteCode` (returns `inviteCode`, `deepLink`, `handle`, `handleLink`).
- **Contacts & Trust:** `contacts.add` (accepts `@handle`, `@handle@<relayMultiaddr>`, `p2pchat://u/<handle>?d=...`, `p2pchat://invite/...`, or base64url invite codes), `contacts.resolveHandle`, `contacts.list`, `contacts.rename` (`{ peerId, displayName }`), `contacts.verify`, `contacts.safetyNumber`, `contacts.resetSession`, `contacts.block`, `contacts.unblock`, `contacts.blockedList`.
- **Conversations & Messaging:** `conversations.list`, `messages.send` (`{ conversationId, content, replyToMessageId? }`), `messages.retry`, `messages.markRead`, `messages.history`.
- **Resumable File Transfers:** `files.send`, `files.accept`, `files.cancel`, `files.list` (`{ conversationId? }`).
- **Real-Time Push Events:** `event.message.received`, `event.message.deliveryStateChanged`, `event.file.offerReceived`, `event.transfer.progress`, `event.network.statusChanged`, `event.security.identityChanged`.
