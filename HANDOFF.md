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



## Phase 7
- What works: end-to-end encryption (additional feature 2). Client-only change in `index.html`: 🔒 Encrypt toggle + shared passphrase. Key = first 32 bytes of SHA-512(passphrase); messages encrypted with TweetNaCl `secretbox` (XSalsa20-Poly1305) with a random 24-byte nonce; wire body = `enc:<nonce b64>:<ciphertext b64>`. Server is unchanged and only ever sees ciphertext. Works on both P1 (JSON) and P2 (CHATBIN); acks, replay, dedupe unaffected (they use `id`, not `body`). Unencrypted mode kept for comparison. Library is served locally (`static/nacl-fast.min.js`) so it works on plain http and without internet.
- What's missing: no automatic key exchange (passphrase shared in person); encrypted-vs-unencrypted measurements (Phase 8)
- Note for Phase 6: store and return `body` exactly as received (no trimming or length limit); encrypted bodies are longer than the plain text
- How to test: two clients, tick 🔒 with the same passphrase → readable; different passphrase → `🔒 [wrong passphrase]`; unticked → `🔒 [encrypted - enter passphrase]`