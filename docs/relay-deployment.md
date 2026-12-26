# Deploying `relay-server` Across Networks (Cloud VPS & Docker Guide)

`relay-server` is a lightweight, zero-trust store-and-forward relay + Ed25519 signed-record discovery node. It observes **only** Signal PQXDH / Double Ratchet ciphertext (never plaintext messages, files, or keys) and enables peers behind different home/mobile NATs or carrier-grade NATs (CGNAT) to discover each other, exchange messages asynchronously while offline (up to 7 days), and stream encrypted file transfers (up to 2 MiB frames).

---

## 1. Quickest Deployment: Docker Compose on Any Cloud VPS

Works on any Linux VM (DigitalOcean Droplet, Hetzner Cloud, AWS EC2/Lightsail, GCP Compute Engine, Oracle Cloud Free Tier, Linode, etc.) with **1 vCPU / 512 MB+ RAM**.

### Step 1 — Open Firewall Port `9100/tcp`
Allow inbound **TCP port `9100`** in both:
1. Your cloud provider's **Security Group / Cloud Firewall** (`0.0.0.0/0` $\rightarrow$ `TCP 9100`).
2. Host firewall (if `ufw` is enabled):
   ```bash
   sudo ufw allow 9100/tcp
   ```
   *(Oracle Cloud Ubuntu images place `iptables` rules ahead of `ufw`; allow `9100` in both the VCN Security List and `iptables`:)*
   ```bash
   sudo iptables -I INPUT 1 -p tcp --dport 9100 -j ACCEPT && sudo netfilter-persistent save
   ```

### Step 2 — Launch with Your Server's Public IP or Domain
Clone the repository onto your VPS, save `P2PCHAT_RELAY_PUBLIC_HOST` into `.env` beside `docker-compose.yml` (supports either a public IPv4 address or a DNS hostname used with `/dns4/<domain>/tcp/9100/p2p/...`), and start `relay-server`:

```bash
echo "P2PCHAT_RELAY_PUBLIC_HOST=203.0.113.42" > .env
docker compose up -d --build
```

*(Why `P2PCHAT_RELAY_PUBLIC_HOST`? Inside a Docker bridge network or AWS/GCP 1:1 NAT VM, the OS network interface has an internal IP like `172.18.0.2`. Passing `P2PCHAT_RELAY_PUBLIC_HOST` makes the startup banner print the exact external multiaddr your desktop clients need.)*

### Step 3 — Grab Your Relay Multiaddr
```bash
docker logs p2p-chat-relay
```
Look for the startup banner:
```text
==================================================================
P2P-Chat Relay & Discovery Server READY
Canonical Peer ID        : 12D3KooWChURXxvw2aMBrU2RBZyzbVtzTxXjdHx57NrpTk8987ED
Data directory           : /data
Listen TCP port          : 9100
Dialable relay multiaddr : /ip4/203.0.113.42/tcp/9100/p2p/12D3KooWChURXxvw2aMBrU2RBZyzbVtzTxXjdHx57NrpTk8987ED
Connect clients with     : --relay /ip4/203.0.113.42/tcp/9100/p2p/12D3KooWChURXxvw2aMBrU2RBZyzbVtzTxXjdHx57NrpTk8987ED
==================================================================
```

> **Persistence:** The Docker named volume `relay_data` (`/data`) persists `identity.key` / `identity.pub`, `relay-discovery.sqlite` (all claimed `@usernames` and signed discovery records), and `relay-spool.sqlite` (offline message spool) across container rebuilds and reboots, keeping the relay's `12D3KooW...` Peer ID stable. A claimed handle is held only while its record is refreshed; after about 6 days offline it can be claimed by someone else.

---

## 2. Bare-Metal JDK 21 Deployment (Without Docker)

Build a self-contained distribution archive locally or on the server:

```bash
./gradlew :relay-server:installDist
```

Run directly with CLI flags (or `systemd`):

```bash
./relay-server/build/install/relay-server/bin/relay-server \
  --port 9100 \
  --data-dir /var/lib/p2p-chat-relay \
  --public-host 203.0.113.42
```

---

## 3. Connecting Clients Across Different Networks

### Zero-Config Desktop App / Standalone Windows `.exe` (Recommended)
Packaged builds (`client-desktop/release/P2P Chat 0.1.0.exe` / `P2P Chat Setup 0.1.0.exe`) and `npm --prefix client-desktop start` auto-launch `node-daemon` in the background and connect to `DEFAULT_PUBLIC_RELAY` (`client-desktop/electron/config.ts`) with no manual flags or separate JDK/Node install:
1. Complete onboarding: enter **Display Name**, claim your **`@username`**, and set your **Vault Passphrase**.
2. Confirm the presence dot in the bottom-left dock turns green.
3. Click **+ New Chat** and search your friend's `@username` to start chatting or send files across Wi-Fi / cellular networks.

### Pointing Clients at a Custom Relay
Override the default relay on **Peer A** and **Peer B** using any of:
- **Environment variable (desktop app or daemon):** `P2PCHAT_RELAY=/ip4/203.0.113.42/tcp/9100/p2p/12D3KooW...` (or `none` / `direct` for direct-only mode)
- **Command-line flag (manual daemon):**
  ```bash
  ./gradlew :node-daemon:runDaemon -Pdaemonargs="--relay /ip4/203.0.113.42/tcp/9100/p2p/12D3KooW..."
  ```
- **Persistent config file (`~/.p2p-chat/config.json`, Windows: `%USERPROFILE%\.p2p-chat\config.json`):**
  ```json
  {
    "configVersion": 1,
    "relays": [
      { "multiaddr": "/ip4/203.0.113.42/tcp/9100/p2p/12D3KooW..." }
    ]
  }
  ```
  *(List multiple relays in `relays` for automatic failover; clients also support `/dns4/<domain>/tcp/9100/p2p/...` multiaddrs for painless server migrations.)*
