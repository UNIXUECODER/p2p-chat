# ADR-0002: Pre-Release Format Reset (§10.5 Format-Break Window)

- **Status:** Accepted & Implemented (Window Closed)
- **Date:** 2026-12-14
- **Supersedes / Extends:** [ADR-0001](0001-wire-protocol-compatibility-policy.md), [`docs/pre-m6h-hardening-plan.md`](../pre-m6h-hardening-plan.md) (§10.5)

## Context

Prior to external release, `docs/pre-m6h-hardening-plan.md` §10.5 established a single, coordinated **format-break window** to land every incompatible wire-protocol and schema change together before backward compatibility guarantees take effect on external builds:

- Unframed raw Netty streams risking message truncation/splitting and leaked libp2p streams (`F-3a`, `F-3b`).
- Lack of multi-OPK lifecycle and rollback protection in discovery records (`F-9`).
- Unauthenticated first-contact Signal identity pinning over relays (`F-5`, `DR-4`).
- Immediate-delete relay spooling causing permanent loss on crash or transient DB errors, plus lack of relay-to-sender store confirmation (`F-8c` / `A-3b`, `DR-10`).
- AES-256-GCM file chunks without Additional Authenticated Data binding transfer/hash/index/size (`F-13g`).
- Absence of a forward-compatible extension mechanism inside fixed wire codecs (`DR-7`).

Simultaneously, already-committed local SQLite databases (`V004`/`V005` in `core-storage`, `V001` in `relay-server`) exist on developer machines, requiring strictly additive SQLite migrations rather than in-place mutation of shipped SQL scripts.

## Decision

We execute one clean pre-release format cut across libp2p bindings, application/relay codecs, AEAD framing, and additive SQLite migrations, and simultaneously close §10.5 permanently:

1. **Length-Prefixed Stream Framing (`/0.2.0` — `F-3a` / `F-3b`):**
   - `EnvelopeProtocol`, `RelayProtocol`, and `DiscoveryProtocol` share `StreamFraming` (`[4-byte length][payload]`, `MAX_FRAME_BYTES = 2 MiB`, stream `reset` on framing violation), bound to `EnvelopeBinding` (`/p2p-chat/envelope/0.2.0`), `RelayBinding` (`/p2p-chat/relay/0.2.0`), and `DiscoveryBinding` (`/p2p-chat/discovery/0.2.0`). Old `/0.1.0` streams are no longer negotiated.

2. **Trailing Length-Prefixed Extensions Block (`DR-7` — `WireExtensions`):**
   - Every bumped binary codec carries a mandatory trailing extension block (`[4-byte length][entries]` capped at `MAX_BLOCK_BYTES = 1024` bytes, each entry `[2-byte unsigned type][2-byte unsigned len][bytes]`).
   - Unknown extension types `< 0x8000` are ignored cleanly for forward compatibility (realizing ADR-0001 Category 2); unknown types `>= 0x8000` are **critical** and rejected fail-closed.
   - Where a codec is signed (`DiscoveryRecordCodec`), the extension block sits inside the signed canonical byte slice.

3. **Bumped Wire Codecs & Formats:**
   - **`DiscoveryRecordCodec` (`FORMAT_MARKER = 0x04`):** Replaces `0x02`/`0x03`. Carries `addresses`, `preKeyBundle` (`PreKeyBundlePoolCodec` `PKP` v1 multi-OPK pool or single `PreKeyBundleCodec`), `relayMultiaddr`, `expiresAt`, signed monotonic `sequence >= 0` and `issuedAt >= 0`, plus `DR-7` extensions inside the Ed25519 signature. Legacy `0x02`/`0x03` records are rejected as `MALFORMED`.
   - **`HandshakeMessageCodec` (`PROTOCOL_VERSION = 2`):** Replaces v1. Adds optional/live-enforced 64-byte Ed25519 `identityBindingSignature` (`"p2p-chat/identity-binding/v1" || senderPeerId || recipientPeerId || senderSignalIdentityKey`) on `HandshakeInitPayload` and `HandshakeResponsePayload`, plus trailing `DR-7` extensions; daemons advertise `"identity-binding"`.
   - **`ChatMessageCodec` (`PROTOCOL_VERSION = 2`):** Replaces v1. Adds `identityBindingSignature` to `ChatMessagePayload` (attached outbound until the peer's first verified inbound reply per `DR-4`), plus trailing `DR-7` extensions across chat, delivery-receipt, and read-receipt payloads.
   - **`FileTransferMessageCodec` (`PROTOCOL_VERSION = 2`) & `ChunkCipher` AAD (`F-13g`):** Replaces v1. Length-prefixes `FileChunkPayload.ciphertext`, adds trailing `DR-7` extensions across offer/request/chunk payloads, and requires AES-256-GCM AAD (`ChunkCipher.aad(transferId, fileHash, chunkIndex, chunkSize)`) on every chunk encrypt/decrypt. Old zero-AAD chunks fail GCM authentication and old v1 wire messages raise `UnsupportedProtocolVersionException`.
   - **`RelayFrameCodec` (`PROTOCOL_VERSION = 2` — `F-8c`, `DR-10`):** Replaces v1. Adds `long spoolId` (`>= 0`), new frame markers `ACK` (`0x05`, client -> relay) and `STORED` (`0x06`, relay -> sender), length-prefixed `payload`, and trailing `DR-7` extensions. Spooled `DELIVER` frames carry `spoolId > 0`; live non-spooled `DELIVER` frames carry `0`.

4. **Provisional Identity Quarantine & Additive Schema Migrations:**
   - **`core-storage` (`V006__identity_binding.sql`):** Adds `provisional INTEGER NOT NULL DEFAULT 0` to `signal_identities`. Inbound TOFU keys are inserted with `provisional = 1` until `Ed25519RecordKeys.verifyIdentityBinding(...)` succeeds; pre-existing identities remain `0` (verified). Unverified inbound messages are quarantined in memory only (`<= 60 s`, `<= 32` messages per peer) and failed/expired provisional identities plus their Signal sessions are atomically removed (`deleteIdentityAndSessionIfProvisional`) without touching verified peers.
   - **`relay-server` (`V002__spool_ack.sql`):** Adds `redelivery_count INTEGER NOT NULL DEFAULT 0` to `spooled_messages`. Spooled deliveries are deleted only on target-authenticated `ACK(spoolId)` (`DELETE ... WHERE id = ? AND target_peer_id = ?`) and capped at `DEFAULT_MAX_REDELIVERIES = 20` attempts before pruning. Clients acknowledge `spoolId > 0` only on terminal outcomes (processed, duplicate, definitively malformed/tampered), never on transient DB errors or shutdown. `RelayRegistry` sends `STORED` to online senders confirming enqueue (`spoolId > 0`) or live forward (`spoolId = 0`).

5. **Configuration Schema (`A-4a`):**
   - `config.json` remains anchored at `"configVersion": 1` (`ConfigLoader`).

## Track A Closure & Explicit Deferrals (§11 Criteria)

Per §11 of `docs/pre-m6h-hardening-plan.md`, closing Track A / §10.5 requires `A-3b` and `A-3d` to be either implemented or explicitly deferred:
- **`A-3b` (`F-8c` ACK-based spool deletion & `STORED` confirmation):** Implemented and closed in this ADR.
- **`A-3d` (`F-7a` global spool quota, per-sender spool quota, and live-path frame size ceiling) and remaining Track F items (`F-7b/c`, `F-8a/b/d`, `F-10`, `F-12`, `F-13e`):** Explicitly **deferred** past the format-break window. All of these operate node-locally or on server-side relay validation without altering any wire frame layout, codec version, or libp2p protocol ID, and can land strictly compatibly under ADR-0001 once external builds exist.

> **Update (2026-12-26):** code for the deferred items above has since been added, except `F-13e`. Current status is in the hardening plan.

## Consequences

- Nodes/relays built prior to this reset (`/0.1.0`, codec `v1`, `0x02`/`0x03` discovery records, un-AAD chunks) cannot communicate with post-reset binaries and fail fast (`UnsupportedProtocolVersionException` / `MALFORMED` / AEAD authentication failure). All local relay and daemon processes must be restarted on matching builds.
- Local SQLite databases migrate forward non-destructively (`core-storage` `V001..V006`; `relay-server` `V001..V002`).
- Going forward, all protocol evolution obeys ADR-0001 directly: new optional fields use `DR-7` non-critical extensions (`< 0x8000`) cleanly without breaking changes.
