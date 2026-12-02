# Peer-to-Peer (P2P) WebRTC DataChannel Mode (`feature-p2p-webrtc`)

This experimental branch adds a **live Client–Server vs. P2P toggle** using browser-native **WebRTC `RTCPeerConnection` DataChannels**.

## How It Works
1. **Signaling (via existing WebSocket server)**:
   - Both JSON (`/ws`) and `CHATBIN v1` (`/ws-bin`, opcode `0x07 = OP_SIGNAL`) support an ephemeral `signal` packet (`from`, `to`, `body`).
   - When Peer A clicks **⚡ P2P → Connect P2P**, the server relays the SDP `offer`, SDP `answer`, and LAN ICE host candidates between Peer A and Peer B without storing them in SQLite.
   - `RTCPeerConnection({ iceServers: [] })` uses LAN host candidates directly so it works offline on a local Wi-Fi network or hotspot with zero internet dependency.
2. **Direct Peer-to-Peer Messaging**:
   - Once the ordered `RTCDataChannel` opens, messages travel **directly phone-to-phone (UDP/SCTP/DTLS)** — completely bypassing the Spring Boot server (you can verify on `/metrics` that server message counts do not increment while chatting in P2P mode!).
   - Each P2P message is confirmed with a direct `p2p_ack` over the DataChannel, displayed with a purple `⚡P2P ✓` bubble and live single-clock P2P RTT.
3. **Built-in Live Comparison**:
   - Clicking **Benchmark P2P vs C/S** sends 30 probe messages directly via WebRTC P2P and 30 via Client–Server WebSocket on the same clock (`performance.now()`), reporting Avg / Min / Max RTT side by side.

## Trade-offs (Client–Server vs. P2P)
- **P2P Pros**: Eliminates the server hop (lower latency on LAN, zero server CPU/bandwidth per message, built-in DTLS encryption).
- **P2P Cons**: Requires both peers to be online simultaneously (no server-side offline replay or central SQLite history); blocked if campus Wi-Fi enforces AP client isolation (use a mobile hotspot for the live demo).
