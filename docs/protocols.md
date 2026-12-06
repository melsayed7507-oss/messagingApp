# Application-Layer Protocols (Phase 4)

The server supports **two simultaneous application-layer protocols** over WebSocket, decoupling wire encoding (`ProtocolCodec`) from core reliability and routing (`ChatService`):

- **Protocol 1 (`/ws`)**: UTF-8 JSON over WebSocket text frames.
- **Protocol 2 (`/ws-bin`)**: `CHATBIN v1` — custom compact binary framing protocol over WebSocket binary frames.
- **Cross-Protocol Interoperability**: Both codecs decode into and encode from a canonical `ChatPacket` model. Client A on JSON can exchange messages in real time with Client B on CHATBIN, and a client can switch protocols live mid-session without losing or duplicating messages (`lastSeen` replay + `id` deduplication).

---

## Protocol 1: JSON over WebSocket (`/ws`)

- **Transport / Framing**: WebSocket text frames carrying UTF-8 JSON objects.
- **Message Format & Rules**:
  - `login`: `{ "type": "login", "from": "ali", "lastSeen": 0 }`
  - `message`: `{ "id": "...", "from": "ali", "to": "sara", "type": "message", "timestamp": 1700000000000, "body": "hello", "seq": 1 }` (`seq` assigned by server)
  - `ack`: `{ "type": "ack", "id": "..." }`
  - `users`: `{ "type": "users", "online": [...], "all": [...], "lastSeenAt": [...] }` (`lastSeenAt[i]` = when `all[i]` was last online, epoch ms; `0` = online or unknown)
  - `ping` / `pong`: `{ "type": "ping", "ts": ..., "lastMsgRttMs": ..., "lastPingRttMs": ... }` ↔ `{ "type": "pong", "ts": ... }`
  - `typing`: `{ "type": "typing", "from": "ali", "to": "sara" }` (typing indicator, see below)
  - `read`: `{ "type": "read", "from": "sara", "to": "ali", "id": "..." }` (read receipt: sara has read ali's messages up to and including `id`)
- **Why Chosen**:
  - Human-readable and self-describing; native `JSON.parse` / `JSON.stringify` in browsers and Jackson on Spring Boot.
  - Trade-off: repeats field names (`"timestamp"`, `"from"`, `"body"`, etc.) and encodes numbers as ASCII decimal text on every packet.

---

## Protocol 2: `CHATBIN v1` Custom Binary Protocol (`/ws-bin`)

- **Transport / Framing**: WebSocket binary frames (`ArrayBuffer` in browser, `BinaryMessage` in Spring) in **Big-Endian (network byte order)**.
- **Encapsulation Layout**:
  - **Header (10 bytes)**:
    - `0..1` (`uint16`): Magic `0x4348` (`"CH"`) — identifies CHATBIN frames
    - `2` (`uint8`): Version `0x01`
    - `3` (`uint8`): Opcode (`1=login`, `2=message`, `3=ack`, `4=users`, `5=ping`, `6=pong`, `7=typing`, `8=read`)
    - `4` (`uint8`): Flags (`0x00`)
    - `5` (`uint8`): Reserved (`0x00`)
    - `6..9` (`uint32`): `payloadLength` (exact byte length of payload)
  - **Payload (`N` bytes)**:
    - Strings use `str16`: `uint16` byte length + raw UTF-8 bytes (no JSON escaping overhead)
    - `0x01 LOGIN`: `str16 from`, `int64 lastSeen`
    - `0x02 MESSAGE`: `str16 id`, `str16 from`, `str16 to`, `int64 timestamp`, `int64 seq`, `str16 body`
    - `0x03 ACK`: `str16 id`
    - `0x04 USERS`: `uint16 onlineCount` + `str16[]`, `uint16 allCount` + `str16[]`, then optionally `uint16 count` + `int64[] lastSeenAt` (one per `all` entry)
    - `0x05 PING`: `int64 clientTs`, `float64 lastMsgRttMs`, `float64 lastPingRttMs`
    - `0x06 PONG`: `int64 clientTs`
    - `0x07 TYPING`: `str16 from`, `str16 to`
    - `0x08 READ`: `str16 id`, `str16 from`, `str16 to`
  - **Trailer (2 bytes)**:
    - `uint16` **CRC-16/CCITT-FALSE** (polynomial `0x1021`, init `0xFFFF`) computed over header + payload.
- **Validation Rules**:
  - Receiver verifies `frame.length == 10 + payloadLength + 2`, magic `0x4348`, version `0x01`, valid opcode, string bounds, and CRC-16 checksum before unwrapping. Malformed frames are rejected and counted under `protocolErrors` without disrupting other connections.
- **Why Chosen**:
  - Eliminates repeated JSON key names and stringified integers, reducing typical chat message wire size (~40–50% smaller for short messages) while demonstrating explicit header/payload/checksum encapsulation.

---

## Typing indicator (`typing`, both protocols)

- **What it does**: while a user types, their client sends `typing` (JSON `{ "type": "typing", "from", "to" }`, CHATBIN opcode `0x07`) at most once every 2 seconds. The recipient shows "typing…" and animated dots for 3.5 seconds after the last signal, or until the actual message arrives.
- **Server handling**: the server replaces `from` with the username bound to the sending session (so nobody can fake someone else typing) and forwards the signal to every open device of `to`, each in that device's own protocol (JSON ↔ CHATBIN works).
- **Deliberately unreliable**: unlike `message`, a typing signal is **not stored, not acked, not replayed and not deduplicated**. If the recipient is offline it is simply dropped. A late "typing…" is worthless, so there is nothing to retransmit — the same reasoning as sending live, loss-tolerant data over UDP instead of TCP.
- **Cost**: about 40 bytes in JSON, 25 bytes in CHATBIN, at most one every 2 s per typing user.

## Read receipts (`read`) and "last seen"

- **Read receipts**: when a chat is open and on screen, the reader's client sends `read` with the id of the latest message it has shown from that person. The sender's client then shows ✓✓ on all of its messages up to that id (✓ = the server acked it, ✓✓ = the other person has seen it).
- Like `typing`, `read` is relayed live and **not stored**: the server replaces `from` with the session's username and forwards it. If the sender is offline, the reader's client sends the receipt again when the `users` list shows them back online, and after every reconnect.
- **Last seen**: when a user's last device disconnects, the server records the time and includes it in `users.lastSeenAt`. Clients show "last seen 5 min ago" for offline contacts. Known limit: kept in server memory, so it is empty after a server restart.

## Joining by QR code

- `GET /api/join` returns the laptop's private IPv4 addresses as `http://<ip>:<port>/` URLs. The metrics dashboard (`/metrics`) shows one as a QR code ("📱 Join from a phone"), so phones join by scanning instead of typing the IP.
