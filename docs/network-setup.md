# Network & Link Layer Setup (Phase 1)

Notes for running the server on a laptop and connecting mobile phones over a shared local Wi-Fi network.

## 1. Server Binding
- Configured in `server/src/main/resources/application.properties`:
  - `server.address=0.0.0.0` (listens on all network interfaces, not just loopback `127.0.0.1`)
  - `server.port=8080`

## 2. Finding the Laptop's LAN IP
- **Windows (PowerShell / CMD)**: run `ipconfig` and note the `IPv4 Address` under **Wireless LAN adapter Wi-Fi** (e.g., `192.168.1.42`).
- **macOS / Linux**: run `ip a` or `ifconfig en0`.

## 3. Opening the Firewall Port (Windows)
Run PowerShell as Administrator once on the server laptop:
```powershell
New-NetFirewallRule -DisplayName "CSEN503 Chat Server 8080" -Direction Inbound -Protocol TCP -LocalPort 8080 -Action Allow
```
*(If using a mobile hotspot or university Wi-Fi, ensure the Windows network profile is set to **Private** or allow the rule on all profiles.)*

## 4. Connecting Mobile Clients
- Connect the server laptop and all phones to the **same Wi-Fi network** (or a single mobile hotspot if campus Wi-Fi enables AP client isolation).
- Open `http://<laptop-ip>:8080` in each phone's browser.
- Open `http://<laptop-ip>:8080/metrics` on the laptop (or another device) to watch live traffic.
