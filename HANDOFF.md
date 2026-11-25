# Handoff notes

## Phase 0
- Done: project skeleton, Spring Boot server project created

## Phase 1
- What works: WebSocket server on port 8080 at /ws, echo test page, logs connects and disconnects, a closed socket doesn't affect other clients, tested with a laptop and phones at the same time
- What's missing: no login, no contacts, no routing between users (Phase 2)
- How to run: cd server, then .\mvnw spring-boot:run, then open http://<laptop-ip>:8080 on a phone
- Network notes: laptop on the same Wi-Fi as the phones, Windows network set to Private, firewall rule added for TCP 8080