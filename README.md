# Real-Time Client-Server Messaging System

CSEN 503 project, Winter 2026.

## What it is
A real-time chat system for phones on the same Wi-Fi or hotspot. A Java server relays messages between web clients over WebSocket, with:
- **Reliable delivery**: client message ids, server acks, per-recipient sequence numbers, replay of missed messages on reconnect, deduplication (no loss, no duplicates)
- **Two application-layer protocols** that run at the same time and can be switched live: JSON and the custom binary `CHATBIN v1`
- **Live server metrics** dashboard (`/metrics`)
- **Two additional features**: registration with persistent SQLite storage, and symmetric end-to-end encryption

## Team
- Ayatullah Hatem (ayaeldoweny)
- Mostafa Mohamed (melsayed7507-oss)
- Rana Karim (ranakarimelgalaly-wq)
- Taha Mohamed (OmegaTMH7283)

## Stack
- Server: Java 21, Spring Boot (Maven), Spring WebSocket
- Client: mobile-friendly web page (HTML and JavaScript), served by the server

## Message format
Every message is JSON:

    { "id": "...", "from": "ali", "to": "sara", "type": "message", "timestamp": 1700000000000, "body": "hello" }

## Application-layer protocols
1. Protocol 1: JSON over WebSocket (`/ws`)
2. Protocol 2: `CHATBIN v1` — Custom binary framing protocol over WebSocket (`/ws-bin`)

See [docs/protocols.md](docs/protocols.md) for wire format, encapsulation rules, and comparison notes.

## Endpoints
- `/` — Mobile-friendly chat client (Register/Login + live Protocol 1 / Protocol 2 toggle)
- `/ws` — WebSocket endpoint for Protocol 1 (JSON)
- `/ws-bin` — WebSocket endpoint for Protocol 2 (`CHATBIN v1` binary)
- `/api/auth/register`, `/api/auth/login`, `/api/auth/logout` — Account registration & PBKDF2 authentication
- `/api/history` — Full persistent conversation history for the authenticated user (SQLite)
- `/metrics` — Live metrics dashboard (streamed over `/ws-metrics`)
- `/api/metrics` — Current server metrics snapshot (JSON)

## Additional features
1. **User Registration, Login & Persistent SQLite Message History** (Phase 6) — Salted PBKDF2-HMAC-SHA256 password hashing, SQLite `users` & `messages` tables, full cross-device history retrieval, and simultaneous multi-device live sync.
2. **Symmetric End-to-End Encryption** (Phase 7) — Each message body is encrypted on the sender's phone and decrypted on the receiver's with TweetNaCl `secretbox` (XSalsa20-Poly1305, random 24-byte nonce per message). The 32-byte key is derived on each phone from a passphrase shared in person (SHA-512, first 32 bytes), so the key never passes through the server. The server only stores and forwards `enc:<nonce>:<ciphertext>`, which is visible in its log as `[msg] ... | body: enc:...`. Works on both protocols; plain mode kept for comparison.

Also included (extras, not one of the two graded features), all on both protocols; see [docs/protocols.md](docs/protocols.md):
- **Typing indicator**: "typing…" with animated dots, relayed live, never stored or acked
- **Read receipts**: ✓ = server received it, ✓✓ = the other person has seen it
- **Last seen**: "last seen 5 min ago" for offline contacts
- **Join by QR code**: the metrics page shows a QR code with the laptop's address, so phones scan instead of typing the IP

## How to run
1. Install JDK 21 or newer (`java -version`).
2. Open a terminal in the `server` folder:
   - macOS / Linux: `./mvnw spring-boot:run` (first time only: `chmod +x mvnw`)
   - Windows: `.\mvnw.cmd spring-boot:run`
3. Wait for `Started ChatApplication`. The server listens on port 8080 on all network interfaces.
4. Find the laptop's IP address (macOS: `ipconfig getifaddr en0`, Windows: `ipconfig`).
5. On each phone, connected to the **same Wi-Fi or hotspot** as the laptop, open `http://<laptop-ip>:8080`.
6. Tap **Register**, create an account, and start chatting. Open `http://<laptop-ip>:8080/metrics` for the live dashboard.

Data is stored in `server/chat.db` (SQLite, not committed). Delete it to start with an empty database.

### Using the features
- **Protocols**: switch between `P1: JSON` and `P2: Binary` at any time, before or after logging in; nothing is lost when switching.
- **Encryption**: tick 🔒 and type the same passphrase on both phones. Messages show as plain text on the phones and as `enc:...` in the server log. A different passphrase shows `🔒 [wrong passphrase]`.
- **Second device / history**: log in with the same account on another device; the full history loads.

## Tests
- Whole-system check against the running server (52 checks: auth, both protocols, acks, typing, read receipts, last seen, encapsulation, duplicates, offline replay, encryption, multi-device, history, bad frames, dead-connection timeout, metrics), from the repository root: `node tests/check-everything.js`; after restarting the server: `node tests/check-everything.js restart`
- Automated tests (protocol codecs, reliability, replay, dedupe, metrics, auth, persistence), from `server/`: `./mvnw test`
- Performance suite (Phase 8), from the repository root with the server running: `java tests/BenchmarkRunner.java --host localhost --port 8080 --count 50` (see [tests/README.md](tests/README.md))
- Encrypted vs. unencrypted comparison (Phase 7, needs Node.js 22+), from the repository root with the server running: `node tests/encryption-benchmark.js`

## Folder structure
- `server/`: Spring Boot server and the web client (in `src/main/resources/static`)
- `docs/`: report and design document
- `server/src/main/java/com/team/chat/`: `ChatHandler` (WebSocket endpoints), `service/` (routing, acks, replay), `protocol/` (JSON and CHATBIN codecs), `auth/` (registration, login), `storage/` (SQLite), `metrics/` (dashboard)
- `tests/`: performance test scripts and results
- `HANDOFF.md`: notes passed between phases

## Git rules
- No direct pushes to `main`
- One branch per phase (`phase-N-name`)
- Every change goes through a pull request reviewed by a teammate