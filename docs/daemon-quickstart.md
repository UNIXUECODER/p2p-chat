# Running the daemon (`DaemonMain`)

`DaemonMain` is the real entry point: no positional arguments, everything from a config file.
The historical milestone demo `Main` classes now live in the `:tools-demos` module.

## Start a relay (once, on a machine both peers can reach)

```
./gradlew :relay-server:run          # default port 9100
```

It prints `/ip4/0.0.0.0/tcp/9100/p2p/<relay-peer-id>`. **`0.0.0.0` is not dialable**: replace it with
the relay machine's real address (e.g. `/ip4/192.168.1.20/tcp/9100/p2p/<relay-peer-id>`).

## Start a daemon

```
./gradlew :node-daemon:runDaemon -Pdaemonargs="--relay /ip4/192.168.1.20/tcp/9100/p2p/<relay-peer-id>"
```

First run creates `~/.p2p-chat/config.json` (Windows: `%USERPROFILE%\.p2p-chat\`) with defaults and
boots in `UNINITIALIZED` mode until `identity.create` is called (via the Desktop UI onboarding modal
or `DaemonRpcCli init <displayName>`). If a vault passphrase is set, subsequent runs boot in `LOCKED`
mode until unlocked via `vault.unlock` (or `--vault-passphrase` / `P2PCHAT_VAULT_PASSPHRASE`). Once
`READY`, the daemon prints peer id, listen address, RPC URL, token file, and **your invite code**.

Two daemons on one machine need separate data dirs and ports, and, if the machine has no LAN
address, `-PallowLoopback=true`:

```
./gradlew :node-daemon:runDaemon -Pdaemonargs="--data-dir C:/p2p/a --listen-port 9301 --rpc-port 9401 --relay <relay>"
./gradlew :node-daemon:runDaemon -Pdaemonargs="--data-dir C:/p2p/b --listen-port 9302 --rpc-port 9402 --relay <relay>"
```

### Config file

```json
{
  "configVersion": 1,
  "dataDir": null,
  "identity": { "displayName": null },
  "network": { "listenPort": 9300, "failoverAfterSeconds": 180 },
  "relays": [ { "multiaddr": "/ip4/192.168.1.20/tcp/9100/p2p/12D3Koo..." } ],
  "rpc": { "port": 9400, "tokenFile": null, "allowedOrigins": [] },
  "files": { "maxAcceptedFileSizeBytes": 2147483648 },
  "discovery": { "recordTtlHours": 144, "refreshHours": 6 }
}
```

*(Note: `DaemonMain` clamps published discovery TTLs above `156` hours so existing `config.json` files with `168` hours retain clock-skew headroom under the relay's 7-day ceiling.)*

Precedence: command-line flag > environment (`P2PCHAT_CONFIG`, `P2PCHAT_DATA_DIR`, `P2PCHAT_RELAY` — comma-separated multiaddrs or `none`/`direct`, `P2PCHAT_VAULT_PASSPHRASE`) > file > default.
Unknown keys are ignored with a warning; a newer `configVersion` is refused; every error names the key.
Multi-relay failover is handled by `RelayManager` (persisting the active relay in `daemon_state`), and
outbound cross-relay delivery to contacts homed on other relays is handled via `ForeignRelayPool`.

## Drive it from the command line

```
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/a init Alice"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/b init Bob"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/b invite"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/a add <invite-code-from-b>"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/a send <b-peer-id> hello there"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/a safety <b-peer-id>"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/b history <a-peer-id>"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/b --watch 60 listen"     # live events
```

Commands: `status init identity invite contacts convs add verify safety send retry history sendfile accept cancel listen raw`.
`--port` selects the daemon (default 9400); the token is read from `<data-dir>/rpc-token`.
Paths given to the Gradle `-P` properties must not contain spaces.

## Deploying a cross-network cloud relay

See [`docs/relay-deployment.md`](relay-deployment.md) for one-command Docker Compose (`Dockerfile` + `docker-compose.yml`) and bare-metal VPS instructions using `--public-host` / `P2PCHAT_RELAY_PUBLIC_HOST`.

## Architecture & protocol notes

- Fresh data directories boot in `UNINITIALIZED` mode until `identity.create` is invoked via the Desktop UI onboarding modal or `DaemonRpcCli init <displayName>` (`F-11a`).
- Multi-relay failover (`RelayManager`) and per-invite discovery lookups (`DiscoveryClientPool`) are active (`A-4b`, `A-4d`), and JSON-RPC handlers run on an isolated Netty `DefaultEventExecutorGroup` (`F-12`) with Logback token scrubbing (`F-11d`).
- Custom libp2p protocols use `/0.2.0` length-prefixed framing (`F-3a`/`F-3b`), bumped binary codecs use version `2` (`HandshakeMessageCodec`, `ChatMessageCodec`, `FileTransferMessageCodec`, `RelayFrameCodec`) with `DR-7` trailing extensions, file chunks enforce AES-GCM AAD (`F-13g`), and signed discovery records use marker `0x04` (`F-9` + `DR-7`), with daemon schema `V009` (`V009__contact_handles.sql`), relay spool schema `V003`, and relay discovery persistence schema `V001` (`relay-discovery.sqlite`) (`ADR-0002`). Discovery publishes perform same-stream FIFO read-after-write verification (`DiscoveryClient.publishAndVerify`). Restart `relay-server` and all `node-daemon` processes on the same build together when upgrading wire formats.
