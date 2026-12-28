# Decentralized P2P Chat & File-Sharing App — Architecture & API Specification (v0.2)

## 1. Design principles

1. **Core is UI-agnostic.** All P2P logic, crypto, storage, and networking live in Java modules that expose *only* a stable, versioned local API. The Electron/JS frontend is a client of that API — nothing else. This is what protects the project from drastic rewrites later: swap the UI framework, add an Android client, add a CLI — none of it touches the core.
2. **Security is not optional or bolted on.** Every message and file is end-to-end encrypted before it touches the network, from the very first commit. There is no "add encryption later" milestone.
3. **Version everything from day one.** Every wire message carries a `protocol_version`. Every local API call is namespaced (`v1.*`). Every peer-to-peer handshake exchanges a capability list. This means adding new message types or fields later is additive, not breaking — old and new nodes can coexist.
4. **Reserve extension points even for features you're deferring.** Example: v1 supports one device per identity, but every message already carries a `device_id` field (always `"0"` for now). When multi-device lands, the wire format doesn't change — only new logic reading a field that already existed.
5. **Local-first.** All data lives on the user's device (SQLite). Nothing is synced to any cloud the project controls, because no such cloud exists.
6. **Direct P2P is preferred, relay is fallback, never a third state.** Every connection is either DIRECT or RELAYED — the app always knows which, and surfaces it (this matters for UX and for debugging later).

### Non-goals for v1 (explicitly deferred, not forgotten)
- Multi-device sync (single device per identity for now — see §13 for the hook)
- Voice/video calls (same peer-connection layer will support it later via WebRTC data/media channels)
- Spam/abuse moderation tooling (local block/report only — no central authority to appeal to)
- Interop with other chat protocols (Matrix, XMPP, etc.)

Being explicit about what is *out* of scope now is itself a "no drastic changes later" decision — it stops the v1 design from silently assuming things it has not actually built.

---

## 2. System overview

```
 JS / Electron UI  <── local WebSocket (JSON-RPC) ──>  Java node-daemon
                                                              │
                                              ┌───────────────┼───────────────┐
                                        core-identity   core-network    core-storage
                                        core-crypto      core-discovery  core-groups
                                                          core-messaging core-filetransfer
                                                              │
                                                    libp2p transport (TCP)
                                                              │
                                        ┌─────────────────────┼─────────────────────┐
                                  direct peer            relay-server          bootstrap/discovery node
```

The Java process (`node-daemon`) is a long-running local process. The Electron app starts it (or connects to an already-running instance) and talks to it purely through the local API defined in §7. Nothing in the UI ever touches libp2p, crypto keys, or SQLite directly.

The `relay-server` is a separately deployable process — anyone can run one. It serves two co-located roles: relaying application traffic between peers that cannot reach each other directly (M3a), and acting as the peer discovery server (M3c). Both roles use the same stable libp2p identity and the same TCP port.

---

## 3. Repository / module structure

```
p2p-chat/
├── settings.gradle.kts
├── build.gradle.kts                  # root, multi-module
├── core-identity/                    # keypair generation, identity storage, key vault
├── core-model/                       # M3d: shared value types (PeerId, DeviceId) — not in this list originally;
│                                      # added when core-network's public API needed to stop leaking
│                                      # io.libp2p.core.PeerId and core-storage needed a real peer_id type
├── core-crypto/                      # PQXDH session establishment, Double Ratchet, EncryptedFrame wire format
├── core-network/                     # jvm-libp2p integration: transport, Envelope/Relay/Discovery protocols
├── core-storage/                     # M3d: SQLite persistence layer, migrations (schema in §9)
├── core-filetransfer/                # M4a/M4b: chunking, per-chunk AES-256-GCM encryption, wire payload codecs (swarm transfer deferred — see §12, M8)
├── core-messaging/                   # M5a: HybridLogicalClock. M5b: chat wire payloads + codec. M5c: ChatListenerMain/ChatSenderMain in node-daemon, real bidirectional 1:1 chat. M5d: dedup + receipt state transitions. M5e: HLC remote-drift guard
├── core-discovery/                   # M6f: DiscoveryRecordV2 — record shape, Ed25519 signing/verification, peer-ID derivation. Depends only on core-model. Not the full DiscoveryService orchestration interface sketched in §5 — see that section for what's still open
├── node-daemon/                      # production daemon composition root, JSON-RPC WebSocket server, and DaemonRpcCli
├── relay-server/                     # standalone deployable relay + discovery node (headless, anyone can run one)
├── tools-demos/                      # archived M0–M6f standalone proof-of-concept and protocol harness entry points
├── client-desktop/                   # Electron + React/TypeScript desktop application
└── docs/
    └── architecture-spec.md          # this document

# Modules from the architecture spec not yet scaffolded — added as each milestone is reached:
# core-groups/                        # CRDT group membership/state, sender-key group encryption
# api-contract/                       # shared .proto + JSON-RPC schema, generated code
# client-android/                     # Kotlin UI — reuses core-* modules directly (same JVM)
```

Each `core-*` module is a separate Gradle subproject. `node-daemon` depends on interfaces, not concrete classes, and any module can be swapped or mocked in tests. Dependencies whose types appear in a module's public API are declared as `api(...)` (with `java-library` applied); pure implementation dependencies are `implementation(...)`.

---

## 4. Domain model (core entities)

**`PeerId` and `DeviceId` are implemented as of M3d**, in `core-model` — see that module's Javadoc for one caveat this sketch doesn't capture: unifying the *type* used everywhere did not also unify the *value* — `core-identity`'s own identity string and the libp2p-derived peer ID used for routing are still two different encodings of the same underlying key (documented in the M1.5 README section). Below is the original design sketch, kept for the rest of the domain model, which is not yet implemented beyond `Identity`/`Contact`/`Message`/`FileTransfer`'s use in `core-storage`.

**`Conversation` gained a real, but narrower, implementation as of M4e** — `core-storage.model.Conversation` matches this sketch's `conversationId`/`type`/`name`/`createdAt` fields but deliberately omits `members`. It exists to close the `messages.conversation_id REFERENCES conversations` foreign-key gap flagged at the end of M4d (see the M4e section of README.md for the full story), not to be the real conversation/membership API — that's `conversation_members`' own read/write access pattern, which is M5 (for a DIRECT conversation's two participants) and M8 (for a GROUP's roster) design work, not something to guess at here.

```java
// A peer's identity is derived from their public key — no central registry assigns it.
public record PeerId(String value) {}          // base58-encoded multihash of the identity public key
public record DeviceId(String value) {}        // "0" for v1; reserved for multi-device

public record Identity(
    PeerId peerId,
    String displayName,
    byte[] identityPublicKey,
    long createdAt
) {}

public record Contact(
    PeerId peerId,
    String displayName,
    boolean verified,        // true once safety-number/QR verification has happened
    long addedAt
) {}

public enum ConversationType { DIRECT, GROUP }

public record Conversation(
    String conversationId,
    ConversationType type,
    String name,             // null for DIRECT (derived from contact name)
    Set<PeerId> members,
    long createdAt
) {}

public enum DeliveryState { SENDING, SENT, DELIVERED, READ, FAILED }

public record Message(
    String messageId,
    String conversationId,
    PeerId senderPeerId,
    DeviceId senderDeviceId,
    String hlcTimestamp,     // hybrid logical clock — see §11 for why not wall-clock
    String contentType,      // "text/plain" | "text/markdown" | "file-ref" | "system"
    byte[] plaintext,        // decrypted, in-memory / local-storage only — never serialized to wire
    DeliveryState state
) {}

public enum TransferState { OFFERED, ACCEPTED, IN_PROGRESS, PAUSED, COMPLETED, FAILED, CANCELLED }

public record FileTransfer(
    String transferId,
    String conversationId,
    String fileName,
    long fileSize,
    String fileHash,         // SHA-256 of full plaintext — also the content-addressed identifier
    int chunkSize,
    int totalChunks,
    TransferState state
) {}
```

---

## 5. Core Java service interfaces

These are the contracts `node-daemon` composes. Each is implemented by exactly one `core-*` module and consumed via its interface elsewhere — no module reaches into another's internals.

```java
// core-identity
public interface IdentityService {
    Identity createIdentity(String displayName);
    Identity loadIdentity() throws IdentityNotFoundException;
    boolean hasIdentity();
    /**
     * The raw 32-byte Ed25519 private key seed (RFC 8032 format) backing this identity.
     * core-network uses this to derive a stable libp2p peer identity from the SAME keypair,
     * instead of generating a random one per process. Returns raw bytes rather than a
     * libp2p-specific type, so core-identity has no dependency on the networking library.
     */
    byte[] rawPrivateKeySeed();
}

// core-network
public interface PeerNetworkService {
    // 3-arg: M1/M1.5/M2b/M2c — Envelope only
    void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage);
    // 4-arg: M3a — Envelope + Relay
    void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage,
               RelayEventHandler relayEventHandler);
    // 5-arg: M3c — Envelope + Relay + Discovery (relay-server only)
    void start(int listenPort, byte[] identityKeySeed, OnEnvelopeMessage onEnvelopeMessage,
               RelayEventHandler relayEventHandler, DiscoveryRequestHandler discoveryRequestHandler);

    void stop() throws Exception;
    String[] listenAddresses();
    long pingPeer(String multiaddr) throws Exception;
    void sendEnvelope(String multiaddr, byte[] data) throws Exception;
    void sendEnvelope(String multiaddr, byte[] data, long timeoutMillis) throws Exception; // M3b
    RelayController connectToRelay(String relayMultiaddr, RelayEventHandler onEvent) throws Exception;
    DiscoveryController connectToDiscovery(String discoveryMultiaddr) throws Exception; // M3c
}

// core-crypto
public interface SecureSessionService {
    void establishSession(SignalProtocolAddress remote, PreKeyBundle remoteBundle) throws Exception;
    EncryptedFrame encrypt(SignalProtocolAddress remote, byte[] plaintext) throws Exception;
    byte[] decrypt(SignalProtocolAddress remote, EncryptedFrame frame) throws Exception;
}

// core-discovery (module scaffolded in M6f, but only the record shape + signing/verification
// so far — DiscoveryRecordCodec, Ed25519RecordKeys, SignedDiscoveryRecord. This orchestration
// interface itself (the actual findPeer/announce composition of core-discovery's record codec
// with core-network's DiscoveryController, plus a bootstrap-node list) is still just the
// original sketch, not yet implemented — that's deferred to M6g/M6h, once there's a live daemon
// loop for "announce on a schedule" to actually mean something; see the M6f section of
// README.md for exactly what's implemented today and why the rest was left for then)
public interface DiscoveryService {
    CompletableFuture<List<PeerAddrInfo>> findPeer(PeerId peerId);
    void announce(PeerId self, List<Multiaddr> addrs);
    void addBootstrapNode(Multiaddr addr);
}

// core-messaging (module scaffolded in M5a, but only HybridLogicalClock so far — this
// MessagingService interface itself is still just the original sketch, not yet implemented;
// see the M5a section of README.md for what's actually there today)
public interface MessagingService {
    String sendMessage(String conversationId, MessageContent content);
    void onMessageReceived(Consumer<Message> handler);
    void markDelivered(String messageId);
    void markRead(String messageId);
    List<Message> getHistory(String conversationId, Pagination page);
}

// core-groups (not yet scaffolded)
public interface GroupService {
    String createGroup(String name, Set<PeerId> members);
    void addMember(String conversationId, PeerId peer);
    void removeMember(String conversationId, PeerId peer);
    GroupState currentState(String conversationId);   // CRDT-merged, always convergent
    void applyRemoteOp(String conversationId, GroupOp op);
}

// core-filetransfer — module scaffolded across M4a-d (chunking/encryption primitives, wire
// payload codecs, real networked transfer, storage-backed resume — see the README). This
// orchestration-level interface itself — offering a transfer, tracking progress, pause/resume
// — was never implemented; M4's demo Mains (FileSenderMain/FileReceiverMain) proved the
// underlying mechanics work without needing this formal API shape. Revisit if/when a client
// (M6) needs a real callable interface rather than console output.
public interface FileTransferService {
    String offerFile(String conversationId, Path localFile);
    void acceptTransfer(String transferId, Path saveLocation);
    void onTransferProgress(Consumer<TransferProgress> listener);
    void pauseTransfer(String transferId);
    void resumeTransfer(String transferId);
    void cancelTransfer(String transferId);
}

// core-storage — scaffolded in M3d, matching this sketch exactly at first (see core-storage's
// StorageService.java for the real interface and its scope note on what's deliberately not
// here yet — full conversation/group/chunk-level methods, left for M4/M5/M8). markChunkReceived
// / missingChunks were added in M4d once file transfer needed them; saveConversation was added
// in M4e to close a foreign-key gap the original five-method sketch didn't anticipate — see
// that method's Javadoc for why it's narrower than full conversation management.
public interface StorageService {
    void saveMessage(Message message);
    List<Message> queryMessages(String conversationId, Pagination page);
    void saveContact(Contact contact);
    void saveFileMetadata(FileTransfer transfer);
    void saveConversation(Conversation conversation);          // M4e
    void markChunkReceived(String transferId, int chunkIndex); // M4d
    List<Integer> missingChunks(String transferId, int totalChunks); // M4d
    <T> T runInTransaction(Supplier<T> work);
}
```

---

## 6. Wire protocol (peer-to-peer)

All formats are hand-written binary codecs. There are no protobuf or `.proto` files. The codec classes are the source of truth; this section is a map to them. Compatibility rules are in [ADR-0001](adr/0001-wire-protocol-compatibility-policy.md).

### libp2p protocols

| Protocol ID | Frame, after a 4-byte length prefix | Codec |
|:---|:---|:---|
| `/p2p-chat/envelope/0.2.0` | encrypted frame (maximum 2 MiB) | `EncryptedFrameCodec` |
| `/p2p-chat/relay/0.2.0` | marker, version `2`, 8-byte spool ID, peer ID, payload, extensions | `RelayFrameCodec` |
| `/p2p-chat/discovery/0.2.0` | marker, version `1`, peer ID, payload | `DiscoveryFrameCodec` |

- Encrypted frame: `0x01` (PreKey) or `0x02` (Whisper), then the libsignal ciphertext.
- Relay markers `0x01`–`0x06`: `FORWARD`, `DELIVER`, `PING`, `PONG`, `ACK`, `STORED`. A spool ID of `0` means the frame was forwarded live and not saved (see P1 in the hardening plan).
- Discovery markers `0x01`–`0x04`: `PUBLISH`, `LOOKUP`, found, not found.

### Application messages (inside the encryption)

Each starts with a marker byte and a version byte (`2`). `ApplicationMessageRouter` dispatches on the marker.

| Marker | Message | Fields |
|:--|:---|:---|
| 0, 1 | Handshake init and response | sender address, capabilities, identity binding signature |
| 2 | Chat message | message ID, sender address, HLC timestamp, conversation ID, content type, content, reply-to ID, identity binding signature, display name, handle |
| 3 | Delivery receipt | conversation ID, message ID |
| 4 | Read receipt | conversation ID, read-up-to HLC timestamp |
| 6 | File offer | transfer ID, sender address, file name, size, SHA-256, chunk size, chunk count, file key |
| 7 | File chunk request | transfer ID, missing chunk indices |
| 8 | File chunk | transfer ID, index, nonce, ciphertext |

Markers 5 (group operation) and 9 (presence) are reserved. They, and unknown markers, are ignored and logged.

Relay and application frames can carry extensions: types below `0x8000` are skipped if unknown.

---

## 7. Local frontend ↔ backend API (JSON-RPC 2.0 over WebSocket)

The Electron app connects to `ws://127.0.0.1:<port>/v1` on launch. Requests/responses are JSON-RPC 2.0; server-initiated events use the same socket with a reserved `event.*` method namespace instead of an `id`.

> **Amendment (post-M6f gap analysis):** a systematic review of this table against the actual backend capabilities M6a–M6f delivered revealed that several methods assume backend infrastructure that doesn't exist yet (read-side storage queries, peer address resolution, event emission, file-transfer integration). The gaps, resolved design decisions, and a revised implementation plan (M6g split into M6g-1 through M6g-4) are captured in `docs/M6g-gap-analysis-and-plan.md`. This table remains the canonical API contract the frontend builds against; the gap analysis document captures the backend implementation plan to deliver it.

**Methods**

| Method | Params | Returns | Scope |
|---|---|---|---|
| `identity.create` | `{ displayName, passphrase? }` | `Identity` | M6g-4 / F-11a |
| `identity.get` | `{}` | `Identity` (with `handle?`) | M6g-4 |
| `identity.setHandle` | `{ handle }` | `Identity` (with signed DR-7 `@handle`) | Post-ADR-0002 |
| `identity.inviteCode` | `{}` | `{ inviteCode, deepLink, handle, handleLink }` | M6h |
| `vault.status` | `{}` | `{ state, locked, passphraseProtected }` | Post-ADR-0002 |
| `vault.unlock` | `{ passphrase }` | `{ state, locked, passphraseProtected }` | Post-ADR-0002 |
| `vault.setPassphrase` | `{ currentPassphrase?, newPassphrase? }` | `{ state, locked, passphraseProtected }` | Post-ADR-0002 |
| `contacts.add` | `{ inviteCode? \| handle?, discoveryAddress?, refresh? }` | `Contact` + `{ conversationId, warnings? }` | M6g-2 / M6g-4 / F-11b |
| `contacts.resolveHandle` | `{ handle, discoveryAddress? }` | `{ found, handle, peerId?, displayName?, relayMultiaddr? }` | Post-ADR-0002 |
| `contacts.list` | `{}` | `Contact[]` | M6g-1 / M6g-4 |
| `contacts.accept` | `{ peerId }` | `Contact` | Hardening P9 |
| `contacts.verify` | `{ peerId, verified? }` | `Contact` | Post-ADR-0002 |
| `contacts.safetyNumber` | `{ peerId }` | `{ peerId, safetyNumber, groups, verified, ... }` | Post-ADR-0002 |
| `contacts.resetSession` | `{ peerId }` | `{ peerId, sessionReset, routeRefreshed, rescheduledOutboxCount }` | Post-ADR-0002 |
| `contacts.block` | `{ peerId, reason? }` | `{ peerId, blocked, blockedAt }` | Post-ADR-0002 |
| `contacts.unblock` | `{ peerId }` | `{ peerId, unblocked }` | Post-ADR-0002 |
| `contacts.blockedList` | `{}` | `BlockedPeer[]` | Post-ADR-0002 |
| `conversations.list` | `{}` | `Conversation[]` | M6g-1 / M6g-4 |
| `conversations.createGroup` | `{ name, memberIds[] }` | `Conversation` | **M8** (CRDT + sender-key) |
| `messages.send` | `{ conversationId, contentType, content, replyToMessageId? }` | `{ messageId, state, failureReason? }` | M6g-2 / M6g-4 / F-8a / F-11f |
| `messages.retry` | `{ messageId }` | `{ messageId, state, failureReason? }` | F-8b |
| `messages.markRead` | `{ conversationId, upToHlcTimestamp? }` | `{ markedCount, hlcTimestamp }` | F-4 / F-11f |
| `messages.history` | `{ conversationId, before?, limit? }` | `{ messages: Message[], nextBefore }` | M6g-4 / F-11c |
| `files.send` | `{ conversationId, filePath }` | `{ transferId, failureReason? }` | M6g-3 / M6g-4 / F-11f |
| `files.accept` | `{ transferId, savePath }` | `{}` | M6g-3 / M6g-4 |
| `files.cancel` | `{ transferId }` | `{}` | F-11f |
| `files.list` | `{ conversationId? }` | `FileTransfer[]` | Post-ADR-0002 |
| `network.status` | `{}` | `NetworkStatus` (`state`: `UNINITIALIZED`\|`LOCKED`\|`READY`, ...) | M6g-4 / A-4f / F-11a |
| `network.connectedPeers` | `{}` | `PeerInfo[]` (`pathStatus`, `connected`, ...) | M6g-2 / M6g-4 / F-11e |

**Invite code format (resolved post-M6f):** `contacts.add`'s `inviteCode` parameter is a base64url-encoded JSON payload: `{ "p": "<libp2p peer ID>", "d": "<discovery/relay multiaddr>", "n": "<display name>" }`. Only `p` is required. The code does *not* contain a pre-key bundle — bundle exchange happens via signed discovery records (M6f), not the invite code itself. See `docs/M6g-gap-analysis-and-plan.md §2.1` for the full resolution flow.

**Example request/response**

```json
// → request
{ "jsonrpc": "2.0", "id": 17, "method": "messages.send",
  "params": { "conversationId": "c_9f2a", "contentType": "text/plain", "content": "hey" } }

// ← response
{ "jsonrpc": "2.0", "id": 17, "result": { "messageId": "m_7bd1" } }
```

**Push events** (no `id`, server → client only)

```json
{ "jsonrpc": "2.0", "method": "event.message.received",
  "params": { "message": { "messageId": "m_7bd2", "conversationId": "c_9f2a",
              "senderPeerId": "12D3Koo...", "contentType": "text/plain",
              "content": "hey back", "hlcTimestamp": "..." } } }

{ "jsonrpc": "2.0", "method": "event.transfer.progress",
  "params": { "transferId": "t_1c88", "chunksReceived": 42, "totalChunks": 500,
              "state": "IN_PROGRESS" } }

{ "jsonrpc": "2.0", "method": "event.network.statusChanged",
  "params": { "status": "RELAYED", "connectedPeerCount": 3 } }

{ "jsonrpc": "2.0", "method": "event.security.identityChanged",
  "params": { "peerId": "12D3Koo...", "messageId": "m_7bd3", "reason": "UNTRUSTED_IDENTITY" } }
```

This is the contract the frontend team can build the entire UI against without waiting on the P2P internals — mock this JSON-RPC server early and the UI work is fully decoupled from the network work.

---

## 8. Security architecture

- **Identity keys**: Ed25519 for the long-term network identity keypair (used to derive the libp2p `PeerId` via `IdentityService.rawPrivateKeySeed()`); Curve25519 (X25519-family, via libsignal's `IdentityKeyPair`) for Signal Protocol session keys. These are **two separate identities by design** — there is no safe conversion from Ed25519 to X25519 in this context, so `SignalIdentityVault` persists a distinct keypair used only for cryptographic sessions.
- **Session establishment**: **PQXDH** (Post-Quantum Extended Triple Diffie-Hellman) — identity key + signed prekey + one-time prekey + **Kyber-1024** post-quantum prekey, allowing session setup even if the recipient is offline at the time. The pre-key bundle is serialized by `PreKeyBundleCodec` (length-prefixed binary fields, matching the 11-arg `PreKeyBundle` constructor order, since libsignal's `PreKeyBundle` is a JNI-backed native object with no built-in serialization).
- **Per-message encryption**: Double Ratchet, giving forward secrecy (compromise of a later key does not expose earlier messages) and post-compromise security (session self-heals after a compromise, given continued communication). Wire-framed as an `EncryptedFrame` record (a 1-byte type marker + raw libsignal ciphertext bytes), encoded by `EncryptedFrameCodec`.
- **Group encryption**: sender-key scheme — each member generates a symmetric sender key, distributes it to every other member over their existing pairwise Double Ratchet sessions, and rotates it whenever membership changes (so a removed member cannot decrypt future messages).
- **File encryption**: each transfer gets a fresh random AES-256-GCM key, sent inside the encrypted file offer; chunks are encrypted with it.
- **At-rest storage**: private key files (`identity.key` and `signal-identity.key`) are encrypted at rest with **AES-256-GCM** (`P2PV` v1 envelope + purpose AAD via `KeyVaultCipher`) under `vault.master` (`VaultKeyManager`), optionally wrapped with a user passphrase using **PBKDF2-HMAC-SHA256** (600,000 iterations, enabling `LOCKED` boot mode). Secret files and SQLite databases are created with owner-only permissions via `SecureFileIO` (POSIX `0600` on Linux/macOS and explicit owner-only NTFS `AclFileAttributeView` DACLs on Windows). **Remaining hardening items:** OS keychain integration (`macOS Keychain` / `Windows DPAPI` / `Linux Secret Service`) and encrypting `p2p-chat.sqlite` (`messages.plaintext_cache`, Signal ratchet blobs, and `-wal`/`-shm` sidecars via `dataDir` ACLs or SQLCipher) are not yet implemented.
- **Used one-time pre-keys** are kept for 14 days, then deleted, so two senders who picked the same published key can both be read. This weakens forward secrecy for those first messages during that period. The local database (chat history and Signal records) is not encrypted.
- **Verification**: expose a "safety number" / QR-code comparison flow so users can verify a contact's identity key out-of-band — this is what defends against a malicious relay or bootstrap node attempting a MITM, since those nodes never see identity keys, only routing metadata.
- **Relay store-and-forward threat model & privacy (Track A-3)**: The relay server observes ciphertext only (all payloads are encrypted under Signal Protocol Double Ratchet or PQXDH sessions). However, the relay inevitably observes routing metadata — specifically the communication graph (`target_peer_id`, `sender_peer_id`, timestamps, and frame lengths). Persisting undelivered frames for offline peers in `relay-spool.sqlite` makes that communication metadata durable on disk rather than transient in memory during recipient downtime. To mitigate disk exhaustion and bound metadata accumulation, the spool enforces strict per-peer quotas (500 messages / 50 MB), a 64 KiB single-frame ceiling, and an immutable 7-day TTL with periodic purge sweeps.

**Library choice:** `org.signal:libsignal-client` (v0.94.0+) — the actively maintained Signal Protocol library, the same code Signal's own applications run. It is **AGPL-3.0 licensed**. Using it during development without distributing the application carries no practical obligation. If this project is ever distributed publicly while depending on it, AGPL's terms apply from that point. This must be revisited before any public release. The library has a native Rust core with JNI bindings — a deliberate exception to the "pure Java core" principle, scoped to `core-crypto` behind its own interface, so it remains swappable.

---

## 9. Storage schema (SQLite, `core-storage`)

**Implemented in M3d**, exactly as below except one correction: `sender_device_id` was missing from this table in earlier drafts of this document despite §4's `Message` record and §13 both describing every message as carrying one — added below and in the real `V001__init.sql`, which is the source of truth if this text and that file ever disagree.

```sql
CREATE TABLE identities (
  peer_id           TEXT PRIMARY KEY,
  display_name      TEXT NOT NULL,
  identity_pubkey   BLOB NOT NULL,
  created_at        INTEGER NOT NULL
);

CREATE TABLE contacts (
  peer_id           TEXT PRIMARY KEY,
  display_name      TEXT,
  verified          INTEGER DEFAULT 0,
  added_at          INTEGER NOT NULL
);

CREATE TABLE conversations (
  conversation_id   TEXT PRIMARY KEY,
  type              TEXT CHECK(type IN ('DIRECT','GROUP')) NOT NULL,
  name              TEXT,
  created_at        INTEGER NOT NULL
);

CREATE TABLE conversation_members (
  conversation_id   TEXT NOT NULL REFERENCES conversations(conversation_id),
  peer_id           TEXT NOT NULL,
  role              TEXT CHECK(role IN ('MEMBER','ADMIN')) DEFAULT 'MEMBER',
  joined_at         INTEGER NOT NULL,
  PRIMARY KEY (conversation_id, peer_id)
);

CREATE TABLE messages (
  message_id        TEXT PRIMARY KEY,
  conversation_id   TEXT NOT NULL REFERENCES conversations(conversation_id),
  sender_peer_id    TEXT NOT NULL,
  sender_device_id  TEXT NOT NULL DEFAULT '0', -- see the correction note above §9
  hlc_timestamp     TEXT NOT NULL,          -- sortable string, see §11
  content_type      TEXT NOT NULL,
  plaintext_cache   TEXT,                    -- decrypted, local-only; never leaves the device
  delivery_state    TEXT CHECK(delivery_state IN ('SENDING','SENT','DELIVERED','READ','FAILED')),
  created_at        INTEGER NOT NULL
);
CREATE INDEX idx_messages_conv_time ON messages(conversation_id, hlc_timestamp);

CREATE TABLE file_transfers (
  transfer_id       TEXT PRIMARY KEY,
  conversation_id   TEXT NOT NULL,
  file_name         TEXT NOT NULL,
  file_size         INTEGER NOT NULL,
  file_hash         TEXT NOT NULL,
  chunk_size        INTEGER NOT NULL,
  total_chunks      INTEGER NOT NULL,
  state             TEXT CHECK(state IN ('OFFERED','ACCEPTED','IN_PROGRESS','PAUSED','COMPLETED','FAILED','CANCELLED')),
  local_path        TEXT,
  created_at        INTEGER NOT NULL
);

CREATE TABLE file_chunk_state (
  transfer_id       TEXT NOT NULL REFERENCES file_transfers(transfer_id),
  chunk_index       INTEGER NOT NULL,
  received          INTEGER DEFAULT 0,
  PRIMARY KEY (transfer_id, chunk_index)
);

CREATE TABLE crdt_ops_log (
  op_id             TEXT PRIMARY KEY,
  conversation_id   TEXT NOT NULL,
  actor_peer_id     TEXT NOT NULL,
  op_type           TEXT NOT NULL,
  op_payload        TEXT NOT NULL,           -- JSON
  hlc_timestamp     TEXT NOT NULL
);
```

Migrations are managed with a versioned-script runner (`V001__init.sql`, `V002__...sql`) applied on daemon startup — never hand-edit the schema in place once shipped.

**M6e-1 added `V002__signal_store.sql`** — persistent storage for Signal Protocol sessions, pre-keys, and remote identity keys, backing a new `SqliteSignalProtocolStore` (`node-daemon`, deliberately not `core-storage` — that module gains no `libsignal-client` dependency by this):

```sql
CREATE TABLE signal_sessions (
  address           TEXT PRIMARY KEY,   -- "<SignalProtocolAddress name>.<deviceId>"
  session_record    BLOB NOT NULL,      -- SessionRecord.serialize()
  updated_at        INTEGER NOT NULL
);

CREATE TABLE signal_pre_keys (
  prekey_id         INTEGER PRIMARY KEY,
  record            BLOB NOT NULL       -- PreKeyRecord.serialize()
);

CREATE TABLE signal_signed_pre_keys (
  signed_prekey_id  INTEGER PRIMARY KEY,
  record            BLOB NOT NULL       -- SignedPreKeyRecord.serialize()
);

CREATE TABLE signal_kyber_pre_keys (
  kyber_prekey_id   INTEGER PRIMARY KEY,
  record            BLOB NOT NULL,      -- KyberPreKeyRecord.serialize()
  used              INTEGER NOT NULL DEFAULT 0   -- flagged, not deleted -- see note below
);

CREATE TABLE signal_identities (
  address           TEXT PRIMARY KEY,
  identity_key      BLOB NOT NULL       -- IdentityKey.serialize()
);
```

Every column is an opaque blob — `.serialize()` in, the matching `byte[]` constructor out, never inspected, per Signal's own guidance for store implementations. Deliberately *not* in this table: this node's own local identity (`IdentityKeyPair` + registration ID), which stays exactly where `SignalIdentityVault` (M2a) already puts it, in `dataDir/signal-identity.key`/`.reg` — only genuinely dynamic runtime state lives here. `signal_kyber_pre_keys.used` is a deliberate departure from the `DELETE`-on-consume approach `signal_pre_keys` uses: `removePreKey` really does `DELETE FROM signal_pre_keys` — the actual point of that table existing at all, since forward secrecy across a restart depends on a consumed one-time prekey being physically gone — but Kyber prekeys in PQXDH are last-resort/reusable rather than strictly single-use, and `markKyberPreKeyUsed` is a genuinely different SPI method from `removePreKey` for exactly that reason.

**`V003__kyber_base_key_replay.sql`** followed once a real build against `libsignal-client` 0.94.0 showed `markKyberPreKeyUsed`'s actual signature takes `(kyberPreKeyId, signedPreKeyId, ECPublicKey baseKey)` and can throw `ReusedBaseKeyException` — real base-key replay protection, not the bare consumption flag `V002` assumed:

```sql
CREATE TABLE signal_kyber_base_keys_seen (
  kyber_prekey_id   INTEGER NOT NULL,
  signed_prekey_id  INTEGER NOT NULL,
  base_key          BLOB NOT NULL,      -- ECPublicKey.serialize()
  PRIMARY KEY (kyber_prekey_id, signed_prekey_id, base_key)
);
```

A new migration, not an edit to `V002` — that table is already applied against real data by the time this was needed, and `V002`'s own comment already states the "never hand-edit the schema in place once shipped" rule this follows. The composite `PRIMARY KEY` does two jobs at once: persists the replay check across a restart (the first draft tracked seen base keys in a plain in-memory `Map`, silently losing that protection every time the daemon restarted — the exact problem this whole section's schema exists to solve, reappearing inside itself), and compares by actual key bytes rather than by Java object identity (the in-memory draft used `Set<ECPublicKey>`, which relies on `ECPublicKey` having value-based `equals()`/`hashCode()` — nothing confirms it does, and SQL's own `PRIMARY KEY` uniqueness sidesteps the question entirely).

**`V004__peer_routes.sql` (M6g-2)** added `peer_routes` (`peer_id`, `direct_multiaddr`, `relay_multiaddr`, `display_name`, `pre_key_bundle`, `last_seen`) with COALESCE-on-null merge upserts via `PeerRoutingTable`.

**`V005__prekey_lifecycle.sql` (F-9 / DR-8)** extended `peer_routes` with `discovery_sequence` and `bundle_fetched_at`, and added `daemon_state (key TEXT PRIMARY KEY, value TEXT NOT NULL)` to persist monotonic local state (such as `discovery.sequence`) across daemon restarts. `SqliteDatabase.openOrCreate` also enables `PRAGMA journal_mode = WAL`, `PRAGMA synchronous = NORMAL`, and `PRAGMA busy_timeout = 5000`.

**`V006__identity_binding.sql` (F-5 / DR-4)** added `signal_identities.provisional INTEGER NOT NULL DEFAULT 0` so inbound TOFU identities stay provisional until an Ed25519 identity-binding signature verifies against the sender's libp2p peer ID. `relay-server` separately added **`V002__spool_ack.sql` (F-8c)** (`spooled_messages.redelivery_count INTEGER NOT NULL DEFAULT 0`, cap `20`, ack-gated target-authenticated delete).

---

## 10. Connectivity: discovery, NAT traversal, relay

> **Amendment (verified against the live `libp2p/jvm-libp2p` repository):** the original version of this section assumed `jvm-libp2p` ships a working Kademlia DHT and mature NAT traversal out of the box, the way go-libp2p does. It does not — the JVM implementation deliberately scoped those out. Checked directly against the project's own component-status table:
> - **Kademlia DHT (peer routing) — not implemented.**
> - **Hole-punching — not implemented.**
> - **Bootstrap/rendezvous discovery — not implemented** (mDNS discovery for LAN is available, in beta).
> - **AutoNAT and Circuit Relay v2 — exist, but are explicitly beta/prototype, not production-tested.**
> - What *is* production-tested: TCP transport, Noise encryption, mplex stream multiplexing, and the `ping` and `identify` protocols.
>
> This does not block M1 — direct LAN connection only needs the production-tested pieces. It does mean the M3 discovery/NAT plan is revised from an original DHT-based design, and this is a good example of exactly the kind of thing this spec exists to catch before it becomes a mid-build surprise.

- **Transport**: libp2p over TCP (via `jvm-libp2p` v1.3.4). QUIC is beta upstream, so it is a later swap-in, not a v1 dependency.
- **Discovery (implemented in M3c)**: a custom publish/lookup protocol, `/p2p-chat/discovery/0.1.0`, co-located with `relay-server`. Peers publish their reachable multiaddr(s) to the discovery server; other peers query by peer ID. This is structurally simpler than integrating a DHT, and reuses the `relay-server` infrastructure already established for relaying. On a LAN, jvm-libp2p's mDNS discovery is also available and may be enabled as a complement.
- **NAT traversal (implemented in M3a/M3b)**: (1) direct connection when both sides have a reachable address; (2) fall back to relaying application traffic through a `relay-server` node using a custom relay protocol (`/p2p-chat/relay/0.1.0`) that we fully control. The relay also doubles as a store-and-forward point for a peer that is currently offline. AutoNAT / Circuit-Relay-v2 / hole-punching remain on the radar as potential upgrades once they mature upstream, but the plan no longer depends on them working.
- **Connectivity status is always surfaced.** `ConnectivityStatus` (DIRECT / RELAYED / UNREACHABLE) is returned by `ConnectionStrategy.send()` and will be exposed through `PeerNetworkService.connectivityStatus()` per peer once the full daemon is wired. The UI must show this — "connecting..." / "relayed" states map directly onto it.
- **Self-address discovery is still an open gap, found by M5c.** `network.listenAddresses()` can return a wildcard bind address (observed: `/ip6/::/tcp/<port>/...` on Windows) rather than a concrete, dialable one — not a problem this section's design anticipated. M5c's `ChatListenerMain`/`ChatSenderMain` resolve this to loopback, which is correct only because that milestone's demo runs both processes on one machine; it is explicitly not a fix for two different physical machines (see `firstDialableAddress`'s own Javadoc). Real self-address discovery — a real LAN IP, or STUN-style external address discovery — is unbuilt and unresolved; worth resolving properly before M6/M7 need peers on different machines to actually reach each other.

> **Amendment (M5d):** the same-machine limitation above is now narrower, though the underlying gap this bullet describes is not closed. `firstDialableAddress` was promoted to `core-network`'s `DialableAddressResolver` and now performs real local network-interface enumeration, resolving a wildcard bind to this machine's actual LAN IP rather than always loopback — same-LAN two-machine chat/file transfer should now work without manual address substitution. Still explicitly unsolved: (1) reachability across different networks/NAT — `ConnectionStrategy`'s direct-first/relay-fallback logic (below) is proven in isolation but not yet wired into the chat/file send paths, which still call `sendEnvelope` directly; and (2) real external/public address discovery (STUN or similar) for a node with no usable LAN address, which remains fully unbuilt. Both are explicitly scoped to M6 — see the M5d section of README.md.

---

## 11. Group messaging & CRDT design

> **Not part of the MVP.** The group design below is kept for later. The HLC paragraph applies to 1:1 messaging today.

Group *membership and metadata* (who is in the group, admin list, group name) is modeled as an operation-based CRDT (an OR-Set for membership) — every membership change is a signed, timestamped operation broadcast to all members, and any member can replay the op log to arrive at the same state regardless of the order operations were received in. This is what makes group state convergent without a central sequencer.

**Why hybrid logical clocks (HLC), not wall-clock timestamps:** peer clocks drift and cannot be trusted for ordering across devices. An HLC combines a physical clock with a logical counter, giving a value that is both roughly time-ordered *and* strictly monotonic per-causal-chain — this is what `hlc_timestamp` is, everywhere it appears in this spec. ~~Use an existing HLC implementation rather than hand-rolling one.~~ **Superseded in M5a:** searched properly before writing any code — there is no maintained, published Java HLC library to depend on (see the M5a section of README.md for what was actually found). Implemented directly against Kulkarni, Demirbas, Madeppa, Avva, Leone, *"Logical Physical Clocks"* (OPODIS 2014 / SUNY Buffalo Tech Report 2014-04), Figure 4, in `core-messaging` (`HlcTimestamp` + `HybridLogicalClock`), verified by compiling and running it directly rather than hand-traced — including deliberately breaking the thread-safety mechanism to confirm the concurrency test actually catches the regression it claims to.

Group *message* encryption uses the sender-key scheme described in §8, not per-member Double Ratchet for every message (that does not scale past a handful of members).

---

## 12. File transfer protocol

1. The sender computes the file’s SHA-256 and splits it into chunks (256 KB by default).
2. The sender generates a random AES-256-GCM file key and sends a file offer, including the key, over the encrypted session.
3. The recipient requests missing chunks, tracked in `file_chunk_state`. The sender encrypts and returns them.
4. The recipient verifies the whole-file SHA-256, marks the transfer `COMPLETED` and confirms with a chunk request listing no chunks.
5. Only that confirmation completes the sender’s side. If it does not arrive, the sender resends the last chunk, which makes a finished recipient confirm again.

Unfinished transfers are reloaded after a restart. The file key is stored in the local database until the transfer is completed or cancelled. An outgoing transfer is resumed only if it is less than 24 hours old and the source file is unchanged in size. If the sender stops answering, the download becomes `PAUSED` and retries every 5 minutes, then fails after 24 idle hours. Both people must be online; chunks are larger than the relay’s 64 KB spool limit.

---

## 13. Multi-device & sync (v1 scope + the hook for later)

**v1: one device per identity.** This sidesteps the single hardest problem in decentralized messaging. It is a real limitation and should be stated as such in the product, not hidden.

**For later:** `PeerId` and `DeviceId` are separate types in the domain model. The wire formats carry no device ID yet, so multi-device linking will need a protocol addition.

---

## 14. Versioning & extensibility strategy

- Every codec carries a version byte; an unsupported version is rejected. Optional additions use extensions (§6, ADR-0001).
- The local API is path-namespaced (`/v1`), so a `/v2` can run alongside it.
- The handshake exchanges a capability list, so two nodes can fall back to shared features.

---

## 15. Error handling & edge case checklist

Concrete failure modes to design against now, not discover later:

- **Peer goes offline mid-file-transfer** → chunk-level resume (§12).
- **Duplicate message delivery** (e.g. via both a direct reconnect and a queued relay copy) → dedup on `message_id` at the storage layer before it ever reaches the UI.
- **Clock skew across peers** → HLC instead of wall-clock for all ordering (§11).
- **Relay node unavailable** → client retries other known relays/bootstrap nodes, and surfaces `UNREACHABLE` connectivity honestly rather than hanging silently.
- **Key compromise / device loss** → identity key rotation path must exist even in v1 (rotating signed prekeys via `rotateSignedPreKey()`), with contacts re-verifying via safety number after a rotation. *(M6e-1 implemented the storage-layer mechanism this depends on: `SqliteSignalProtocolStore.saveIdentity` distinguishes "first time seeing this address" from "a genuinely different identity replacing a previously-trusted one" and reports which happened; `isTrustedIdentity` refuses the latter case outright rather than silently accepting a swapped key. The UI flow itself — surfacing that change to the user, prompting safety-number re-verification — is not built; this is only the signal a future UI would consume.)*
- **Group membership race** (two admins remove different members simultaneously) → resolved automatically by the CRDT merge (§11) rather than needing a "last writer wins" special case.
- **Malicious or spam peer** → local block-list enforced client-side (no central authority to appeal to, so this must be usable and prominent in the UI from v1).
- **Discovery record spoofing** → published records are signed and carry a sequence number; clients verify both.
- **A message cannot be decrypted** → the recipient shows a notice, starts a fresh session from the sender’s published bundle and sends a signed handshake with the `resend-unconfirmed` capability. The sender resends what has no receipt. Limited to once an hour per peer (resends: once per 5 minutes). The pinned identity key is never reset by this.
- **A name is only a claim** → a contact the app creates for an incoming sender is unaccepted (`accepted: false` in `contacts.list`) until the user adds or accepts it (`contacts.accept`). Claimed names that match another contact or start with `@` are not used, and a username is taken only from the user’s own relay directory.

---

## 16. Technology stack summary

| Concern | Choice |
|---|---|
| P2P networking | `jvm-libp2p` v1.3.4 (TCP transport, Noise encryption, mplex, ping/identify — production-tested pieces only; see §10 amendment). Not on Maven Central — hosted on Cloudsmith, JitPack, and Consensys artifact repos; all three are added to `repositories {}` in the root `build.gradle.kts`. |
| Encryption | `org.signal:libsignal-client` v0.94.0+ (PQXDH + Double Ratchet — the real, current Signal Protocol library; AGPL-3.0, see §8) + standard JDK `java.security` (Ed25519 keypair generation, SHA-256) |
| File transfer | Own chunked protocol (`core-filetransfer`), AES-256-GCM |
| Local persistence | SQLite (via JDBC), hand-written versioned migrations |
| Local API transport | WebSocket + JSON-RPC 2.0 |
| Desktop UI | Electron + React/TypeScript |
| Build system | Gradle multi-module (Kotlin DSL), JDK 21 toolchain |

---

## 17. Build order & milestones

| Milestone | Scope | State |
|:--|:---|:---|
| M0–M2 | Identity, direct connection, end-to-end encryption | Built |
| M3 | Relay and discovery | Built |
| M4 | File transfer and chunk tracking | Built |
| M5 | 1:1 messaging and receipts | Built; see P1, P2, P5 |
| M6 | Daemon and local API, plus hardening | Built |
| M7 | Electron desktop client | Built |
| M8 | Group chat | Not part of the MVP |
| M9 | Packaging | Windows standalone build done; rest in progress |

Current status: [hardening plan](pre-m6h-hardening-plan.md). Detailed history: [milestone journal](history/milestone-journal.md).
