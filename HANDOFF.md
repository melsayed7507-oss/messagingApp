# Handoff notes

## Phase 0
- Done: project skeleton, Spring Boot server project created

## Phase 1
- Done: WebSocket server on port 8080 at /ws, echo test, logs connects and disconnects, closed sockets handled

## Phase 2
- Done: login with a username, contact list, message routing, separate chat log per contact

## Phase 3
- What works: client-generated message ids, server acks, server stores messages per recipient with sequence numbers, replay of missed messages on reconnect (lastSeen), client auto-reconnect with backoff, heartbeat ping/pong, offline send queue (pending messages resent after reconnect), dedupe by id on server and client
- What's missing: messages live in server memory only (lost if the server restarts), no protocol 2 yet (Phase 4), no metrics (Phase 5)
- How to run: cd server, then .\mvnw spring-boot:run, then open http://<laptop-ip>:8080 on a phone
- Message types: login {from, lastSeen}, message {id, from, to, timestamp, body, seq added by server}, ack {id}, users {online, all}, ping and pong
- Tests done: recipient offline then returns (5 messages, once each), sender offline then returns (3 messages, once each), disconnect mid-send

## Phase 4
- What works: Protocol 2 (`CHATBIN v1` custom binary protocol with 10-byte header, length-prefixed UTF-8 fields, 64-bit seq/timestamp, and CRC-16/CCITT-FALSE trailer) on `/ws-bin` alongside Protocol 1 (JSON) on `/ws`; protocol-agnostic `ChatService` + `ProtocolCodec` allow simultaneous mixed-protocol chat (JSON <-> Binary); live protocol toggle in `index.html` preserves `lastSeq`, `pending`, and `seenIds` so switching mid-chat loses or duplicates nothing; protocol documentation added in `docs/protocols.md`
- What's missing: persistent database storage (Phase 6), additional features (Phase 6–7)
- How to run: `cd server`, then `.\mvnw spring-boot:run`, open `http://<laptop-ip>:8080` and switch between `P1: JSON` and `P2: Binary`

## Phase 5
- What works: `MetricsService` tracks active chat connections (total and per-protocol, excluding `/ws-metrics` observers), sliding 1-second messages/sec + peak rate + 60s history, total messages/acks/replays/duplicates/errors, per-protocol message & wire-byte counts, server processing time, and single-clock client-reported RTT (message ack RTT & heartbeat ping RTT); live `/metrics` dashboard (`metrics.html` fed by `/ws-metrics`) and `GET /api/metrics` JSON endpoint
- What's missing: Phase 6–8 features and automated multi-client performance scripts in `tests/`
- How to run: open `http://<laptop-ip>:8080/metrics` while two clients chat on `http://<laptop-ip>:8080`
- Tests done: `BinaryProtocolCodecTest` (all 6 opcodes round-trip, Unicode, size comparison, CRC/magic/version/truncation rejection) and `MultiProtocolAndMetricsIntegrationTest` (cross-protocol chat, offline replay across protocols, dedupe, `/api/metrics`, `/ws-metrics`, `/metrics`)

## Phase 6
- What works: User registration & login (`POST /api/auth/register`, `POST /api/auth/login`, `POST /api/auth/logout`) with salted PBKDF2-HMAC-SHA256 password hashing and Bearer session tokens; persistent SQLite storage (`DatabaseService` in WAL mode, `users` + `messages` tables with DB-level `UNIQUE(sender, msg_id)` dedupe and monotonic per-recipient `seq` surviving server restarts); `GET /api/history` loads full sent+received history on login from any device; multi-device session sync in `ChatService` (same account logged in on 2+ devices receives live messages and sent-message sync simultaneously); audit fixes (symmetric JS `CHATBIN` trailing-byte validation, `handleTransportError` cleanup, `docs/network-setup.md`)
- What's missing: Phase 7 (Additional Feature 2 — teammate's phase), Phase 8 (performance benchmarks), Phase 9 (3-page PDF report)
- How to run: `cd server`, then `.\mvnw spring-boot:run`, open `http://<laptop-ip>:8080`, register an account, send messages, then log in with the same account from a second browser/phone to verify synced history
- Tests done: `AuthAndPersistenceIntegrationTest` (register, duplicate 409, hashed password check, bad login 401, unauth history 401, simultaneous multi-device live sync, 3rd-device full history retrieval) + all existing Phase 1–5 tests pass

## Phase 7
- What works: end-to-end encryption (additional feature 2). Client-only change in `index.html`: 🔒 Encrypt toggle + shared passphrase. Key = first 32 bytes of SHA-512(passphrase); messages encrypted with TweetNaCl `secretbox` (XSalsa20-Poly1305) with a random 24-byte nonce; wire body = `enc:<nonce b64>:<ciphertext b64>`. Server is unchanged and only ever sees ciphertext. Works on both P1 (JSON) and P2 (CHATBIN); acks, replay, dedupe unaffected (they use `id`, not `body`). Unencrypted mode kept for comparison. Library is served locally (`static/nacl-fast.min.js`) so it works on plain http and without internet.
- What's missing: no automatic key exchange (passphrase shared in person); encrypted-vs-unencrypted measurements (Phase 8)
- Note for Phase 6: store and return `body` exactly as received (no trimming or length limit); encrypted bodies are longer than the plain text
- How to test: two clients, tick 🔒 with the same passphrase → readable; different passphrase → `🔒 [wrong passphrase]`; unticked → `🔒 [encrypted - enter passphrase]`

## Phase 8
- What works: Zero-dependency Java 21 performance benchmark suite in `tests/BenchmarkRunner.java` + usage guide in `tests/README.md`; measures single-clock latency (50 msgs, avg/min/max/p95), Protocol 1 (JSON) vs Protocol 2 (`CHATBIN v1`) latency & wire-size overhead (short & medium payloads), scalability (2, 10, 25, 50 concurrent connections), Phase 6 SQLite auth/history scaling (10/50/200 messages), and Plaintext vs AES-256-GCM encryption comparison; includes `--mode wifi --label near|far` for Wi-Fi proximity testing; exports Markdown & CSV to `tests/results/`
- What's missing: Re-run `--mode wifi` on two physical devices (near vs far from AP) and re-run once Phase 7 is merged into `main`
- How to run: Start server (`cd server; .\mvnw spring-boot:run`), then run `java tests/BenchmarkRunner.java --host localhost --port 8080 --count 50`
