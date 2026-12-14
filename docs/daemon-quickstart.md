# Running the daemon (`DaemonMain`)

`DaemonMain` is the real entry point: no positional arguments, everything from a config file.
The milestone demo `Main` classes still exist and are unchanged.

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

First run creates `~/.p2p-chat/config.json` (Windows: `%USERPROFILE%\.p2p-chat\`) with defaults,
creates an identity (display name from `identity.displayName`, default `anonymous`), and prints:
peer id, listen address, RPC URL, token file, and **your invite code**.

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
  "network": { "listenPort": 9300 },
  "relays": [ { "multiaddr": "/ip4/192.168.1.20/tcp/9100/p2p/12D3Koo..." } ],
  "rpc": { "port": 9400, "tokenFile": null, "allowedOrigins": [] },
  "files": { "maxAcceptedFileSizeBytes": 2147483648 },
  "discovery": { "recordTtlHours": 24, "refreshHours": 6 }
}
```

Precedence: command-line flag > environment (`P2PCHAT_CONFIG`, `P2PCHAT_DATA_DIR`) > file > default.
Unknown keys are ignored with a warning; a newer `configVersion` is refused; every error names the key.
Only the first entry of `relays` is used for now.

## Drive it from the command line

```
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/b invite"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/a add <invite-code-from-b>"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/a send <b-peer-id> hello there"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/b history <a-peer-id>"
./gradlew -q :node-daemon:rpc -Prpcargs="--data-dir C:/p2p/b --watch 60 listen"     # live events
```

Commands: `status identity invite contacts convs add send history sendfile accept listen raw`.
`--port` selects the daemon (default 9400); the token is read from `<data-dir>/rpc-token`.
Paths given to the Gradle `-P` properties must not contain spaces.

## Known limitations & notes

- First run auto-creates the identity; the "create it over RPC" flow is plan item F-11a.
- An invite's own discovery address (`d`) is currently ignored by `DaemonMain` lookups, which query the daemon's configured relay (A-4b / A-4d item 1).
- Logging is plain `System.out`; JSON-RPC handlers run on the WebSocket I/O thread (F-12).
- Custom libp2p protocols use `/0.2.0` length-prefixed framing (`F-3a`/`F-3b`), bumped binary codecs use version `2` (`HandshakeMessageCodec`, `ChatMessageCodec`, `FileTransferMessageCodec`, `RelayFrameCodec`) with `DR-7` trailing extensions, file chunks enforce AES-GCM AAD (`F-13g`), and signed discovery records use marker `0x04` (`F-9` + `DR-7`), with daemon schema `V006` and relay spool schema `V002` (`ADR-0002`): restart `relay-server` and all `node-daemon` processes on the same build together.
