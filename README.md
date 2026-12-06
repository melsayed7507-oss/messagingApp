# Real-Time Client-Server Messaging System

CSEN 503 project, Winter 2026.

## Team
- Name 1 (GitHub username)
- Name 2 (GitHub username)
- Name 3 (GitHub username)
- Name 4 (GitHub username)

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
2. *(Phase 7 — in progress by Teammate C)*

## How to run
1. Install JDK 21.
2. Open a terminal in the `server` folder.
3. Run `.\mvnw spring-boot:run`
4. On a phone on the same Wi-Fi, open `http://<laptop-ip>:8080`

## Folder structure
- `server/`: Spring Boot server and the web client (in `src/main/resources/static`)
- `docs/`: report and design document
- `tests/`: performance test scripts
- `HANDOFF.md`: notes passed between phases

## Git rules
- No direct pushes to `main`
- One branch per phase (`phase-N-name`)
- Every change goes through a pull request reviewed by a teammate