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
  - `users`: `{ "type": "users", "online": [...], "all": [...] }`
  - `ping` / `pong`: `{ "type": "ping", "ts": ..., "lastMsgRttMs": ..., "lastPingRttMs": ... }` ↔ `{ "type": "pong", "ts": ... }`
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
    - `3` (`uint8`): Opcode (`1=login`, `2=message`, `3=ack`, `4=users`, `5=ping`, `6=pong`)
    - `4` (`uint8`): Flags (`0x00`)
    - `5` (`uint8`): Reserved (`0x00`)
    - `6..9` (`uint32`): `payloadLength` (exact byte length of payload)
  - **Payload (`N` bytes)**:
    - Strings use `str16`: `uint16` byte length + raw UTF-8 bytes (no JSON escaping overhead)
    - `0x01 LOGIN`: `str16 from`, `int64 lastSeen`
    - `0x02 MESSAGE`: `str16 id`, `str16 from`, `str16 to`, `int64 timestamp`, `int64 seq`, `str16 body`
    - `0x03 ACK`: `str16 id`
    - `0x04 USERS`: `uint16 onlineCount` + `str16[]`, `uint16 allCount` + `str16[]`
    - `0x05 PING`: `int64 clientTs`, `float64 lastMsgRttMs`, `float64 lastPingRttMs`
    - `0x06 PONG`: `int64 clientTs`
  - **Trailer (2 bytes)**:
    - `uint16` **CRC-16/CCITT-FALSE** (polynomial `0x1021`, init `0xFFFF`) computed over header + payload.
- **Validation Rules**:
  - Receiver verifies `frame.length == 10 + payloadLength + 2`, magic `0x4348`, version `0x01`, valid opcode, string bounds, and CRC-16 checksum before unwrapping. Malformed frames are rejected and counted under `protocolErrors` without disrupting other connections.
- **Why Chosen**:
  - Eliminates repeated JSON key names and stringified integers, reducing typical chat message wire size (~40–50% smaller for short messages) while demonstrating explicit header/payload/checksum encapsulation.
