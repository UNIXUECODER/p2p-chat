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

### Step 2 — Launch with Your Server's Public IP or Domain
Clone the repository onto your VPS and start `relay-server`, passing your server's public IPv4 address (or DNS hostname) in `P2PCHAT_RELAY_PUBLIC_HOST`:

```bash
P2PCHAT_RELAY_PUBLIC_HOST=203.0.113.42 docker compose up -d --build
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

> **Persistence:** The Docker named volume `relay_data` (`/data`) persists `identity.key` / `identity.pub` and `relay-spool.sqlite` across container rebuilds and reboots, keeping the relay's `12D3KooW...` Peer ID permanent.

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

On **Peer A** (e.g., home Wi-Fi in Mumbai) and **Peer B** (e.g., mobile hotspot or university network in Bengaluru), configure both `node-daemon` instances with your deployed relay multiaddr:

### Option A — Via Command Line Flag
```bash
./gradlew :node-daemon:runDaemon -Pdaemonargs="--relay /ip4/203.0.113.42/tcp/9100/p2p/12D3KooW..."
```

### Option B — Permanently in `~/.p2p-chat/config.json` (Windows: `%USERPROFILE%\.p2p-chat\config.json`)
```json
{
  "configVersion": 1,
  "relays": [
    { "multiaddr": "/ip4/203.0.113.42/tcp/9100/p2p/12D3KooW..." }
  ]
}
```
*(You can list multiple relays in `relays` for automatic failover!)*

Then launch `client-desktop` (`npm start` inside `client-desktop/`):
1. On first run, choose your display name in the **Create Identity** prompt.
2. Confirm the top status indicator turns green: **`Relay connected`**.
3. Click **My Invite**, send the invite string to your friend on any channel, and have them paste it into **+ Add Contact**.
4. Chat messages, read/delivery receipts, offline store-and-forward spooling, and multi-megabyte encrypted file transfers will now traverse the cloud relay seamlessly!
