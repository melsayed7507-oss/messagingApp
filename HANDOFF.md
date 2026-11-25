# Handoff notes

## Phase 0
- Done: project skeleton, Spring Boot server project created

## Phase 1
- Done: WebSocket server on port 8080 at /ws, echo test, logs connects and disconnects, closed sockets handled

## Phase 2
- What works: login with a username, online contact list, two-way messages routed by username, separate chat log per contact, tested with phone and laptop
- What's missing: no reliability yet (messages to offline users are lost, no acks, no reconnect), which is Phase 3
- How to run: cd server, then .\mvnw spring-boot:run, then open http://<laptop-ip>:8080 on a phone
- Message format: { id, from, to, type, timestamp, body }, with type "login", "message" or "users"