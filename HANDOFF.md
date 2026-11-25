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