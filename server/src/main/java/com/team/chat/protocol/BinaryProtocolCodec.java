package com.team.chat.protocol;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.WebSocketMessage;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Protocol 2 codec: CHATBIN v1 custom binary framing protocol over WebSocket binary frames.
 *
 * Frame layout (Big-Endian / Network Byte Order):
 *   [0..1]   uint16  Magic = 0x4348 ("CH")
 *   [2]      uint8   Version = 0x01
 *   [3]      uint8   Opcode (1=login, 2=message, 3=ack, 4=users, 5=ping, 6=pong, 7=typing, 8=read)
 *   [4]      uint8   Flags = 0x00
 *   [5]      uint8   Reserved = 0x00
 *   [6..9]   uint32  PayloadLength (N bytes)
 *   [10..10+N-1]     Payload (type-specific length-prefixed UTF-8 strings and fixed 64-bit numbers)
 *   [10+N..10+N+1]   uint16 CRC-16/CCITT-FALSE checksum over header + payload
 */
@Component
public class BinaryProtocolCodec implements ProtocolCodec {

    public static final int MAGIC = 0x4348;
    public static final byte VERSION = 0x01;
    public static final int HEADER_SIZE = 10;
    public static final int TRAILER_SIZE = 2;

    public static final byte OP_LOGIN = 0x01;
    public static final byte OP_MESSAGE = 0x02;
    public static final byte OP_ACK = 0x03;
    public static final byte OP_USERS = 0x04;
    public static final byte OP_PING = 0x05;
    public static final byte OP_PONG = 0x06;
    public static final byte OP_TYPING = 0x07;
    public static final byte OP_READ = 0x08;

    @Override
    public ProtocolType protocol() {
        return ProtocolType.BINARY;
    }

    @Override
    public ChatPacket decodeBinary(byte[] frame) throws ProtocolException {
        if (frame == null || frame.length < HEADER_SIZE + TRAILER_SIZE) {
            throw new ProtocolException("CHATBIN frame too short: " + (frame == null ? 0 : frame.length));
        }

        ByteBuffer buf = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN);
        int magic = Short.toUnsignedInt(buf.getShort());
        if (magic != MAGIC) {
            throw new ProtocolException(String.format("Invalid CHATBIN magic: 0x%04X", magic));
        }

        byte version = buf.get();
        if (version != VERSION) {
            throw new ProtocolException("Unsupported CHATBIN version: " + (version & 0xFF));
        }

        byte opcode = buf.get();
        buf.get(); // flags (reserved for future extensions)
        buf.get(); // reserved

        long payloadLenUnsigned = Integer.toUnsignedLong(buf.getInt());
        if (payloadLenUnsigned > Integer.MAX_VALUE - HEADER_SIZE - TRAILER_SIZE) {
            throw new ProtocolException("CHATBIN payload length out of bounds: " + payloadLenUnsigned);
        }
        int payloadLen = (int) payloadLenUnsigned;
        int expectedTotalLen = HEADER_SIZE + payloadLen + TRAILER_SIZE;
        if (frame.length != expectedTotalLen) {
            throw new ProtocolException("CHATBIN length mismatch: expected " + expectedTotalLen + ", got " + frame.length);
        }

        int crcOffset = HEADER_SIZE + payloadLen;
        int expectedCrc = ((frame[crcOffset] & 0xFF) << 8) | (frame[crcOffset + 1] & 0xFF);
        int actualCrc = crc16Ccitt(frame, 0, crcOffset);
        if (expectedCrc != actualCrc) {
            throw new ProtocolException(String.format("CHATBIN CRC mismatch: expected 0x%04X, got 0x%04X", expectedCrc, actualCrc));
        }

        ByteBuffer payload = ByteBuffer.wrap(frame, HEADER_SIZE, payloadLen).order(ByteOrder.BIG_ENDIAN);
        ChatPacket packet = new ChatPacket();
        switch (opcode) {
            case OP_LOGIN -> {
                packet.setType("login");
                packet.setFrom(readStr16(payload));
                packet.setLastSeen(readLong(payload));
            }
            case OP_MESSAGE -> {
                packet.setType("message");
                packet.setId(readStr16(payload));
                packet.setFrom(readStr16(payload));
                packet.setTo(readStr16(payload));
                packet.setTimestamp(readLong(payload));
                packet.setSeq(readLong(payload));
                packet.setBody(readStr16(payload));
            }
            case OP_ACK -> {
                packet.setType("ack");
                packet.setId(readStr16(payload));
            }
            case OP_USERS -> {
                packet.setType("users");
                packet.setOnline(readStrList(payload));
                packet.setAll(readStrList(payload));
                if (payload.hasRemaining()) {               // optional: last-seen times, one per "all" entry
                    packet.setLastSeenAt(readLongList(payload));
                }
            }
            case OP_PING -> {
                packet.setType("ping");
                packet.setClientTs(readLong(payload));
                packet.setLastMsgRttMs(readDouble(payload));
                packet.setLastPingRttMs(readDouble(payload));
            }
            case OP_PONG -> {
                packet.setType("pong");
                packet.setClientTs(readLong(payload));
            }
            case OP_TYPING -> {
                packet.setType("typing");
                packet.setFrom(readStr16(payload));
                packet.setTo(readStr16(payload));
            }
            case OP_READ -> {
                packet.setType("read");
                packet.setId(readStr16(payload));
                packet.setFrom(readStr16(payload));
                packet.setTo(readStr16(payload));
            }
            default -> throw new ProtocolException("Unknown CHATBIN opcode: " + (opcode & 0xFF));
        }

        if (payload.hasRemaining()) {
            throw new ProtocolException("Trailing unparsed bytes in CHATBIN payload: " + payload.remaining());
        }
        return packet;
    }

    @Override
    public WebSocketMessage<?> encode(ChatPacket packet) throws ProtocolException {
        if (packet == null || packet.getType() == null) {
            throw new ProtocolException("Cannot encode null packet or type");
        }

        ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(64);
        byte opcode;
        switch (packet.getType()) {
            case "login" -> {
                opcode = OP_LOGIN;
                writeStr16(payloadStream, packet.getFrom());
                writeLong(payloadStream, packet.getLastSeen());
            }
            case "message" -> {
                opcode = OP_MESSAGE;
                writeStr16(payloadStream, packet.getId());
                writeStr16(payloadStream, packet.getFrom());
                writeStr16(payloadStream, packet.getTo());
                writeLong(payloadStream, packet.getTimestamp());
                writeLong(payloadStream, packet.getSeq());
                writeStr16(payloadStream, packet.getBody());
            }
            case "ack" -> {
                opcode = OP_ACK;
                writeStr16(payloadStream, packet.getId());
            }
            case "users" -> {
                opcode = OP_USERS;
                writeStrList(payloadStream, packet.getOnline());
                writeStrList(payloadStream, packet.getAll());
                writeLongList(payloadStream, packet.getLastSeenAt());
            }
            case "ping" -> {
                opcode = OP_PING;
                writeLong(payloadStream, packet.getClientTs());
                writeDouble(payloadStream, packet.getLastMsgRttMs());
                writeDouble(payloadStream, packet.getLastPingRttMs());
            }
            case "pong" -> {
                opcode = OP_PONG;
                writeLong(payloadStream, packet.getClientTs());
            }
            case "typing" -> {
                opcode = OP_TYPING;
                writeStr16(payloadStream, packet.getFrom());
                writeStr16(payloadStream, packet.getTo());
            }
            case "read" -> {
                opcode = OP_READ;
                writeStr16(payloadStream, packet.getId());
                writeStr16(payloadStream, packet.getFrom());
                writeStr16(payloadStream, packet.getTo());
            }
            default -> throw new ProtocolException("Unsupported CHATBIN packet type: " + packet.getType());
        }

        byte[] payloadBytes = payloadStream.toByteArray();
        int totalLen = HEADER_SIZE + payloadBytes.length + TRAILER_SIZE;
        byte[] frame = new byte[totalLen];

        ByteBuffer out = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN);
        out.putShort((short) MAGIC);
        out.put(VERSION);
        out.put(opcode);
        out.put((byte) 0x00); // flags
        out.put((byte) 0x00); // reserved
        out.putInt(payloadBytes.length);
        out.put(payloadBytes);

        int crc = crc16Ccitt(frame, 0, HEADER_SIZE + payloadBytes.length);
        out.putShort((short) crc);

        return new BinaryMessage(frame);
    }

    /**
     * Computes CRC-16/CCITT-FALSE (poly 0x1021, init 0xFFFF) over the specified byte range.
     */
    public static int crc16Ccitt(byte[] data, int offset, int length) {
        int crc = 0xFFFF;
        for (int i = offset; i < offset + length; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int bit = 0; bit < 8; bit++) {
                if ((crc & 0x8000) != 0) {
                    crc = ((crc << 1) ^ 0x1021) & 0xFFFF;
                } else {
                    crc = (crc << 1) & 0xFFFF;
                }
            }
        }
        return crc;
    }

    private static void writeStr16(ByteArrayOutputStream out, String value) throws ProtocolException {
        byte[] utf8 = value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > 65535) {
            throw new ProtocolException("String exceeds uint16 max byte length: " + utf8.length);
        }
        out.write((utf8.length >>> 8) & 0xFF);
        out.write(utf8.length & 0xFF);
        out.writeBytes(utf8);
    }

    private static String readStr16(ByteBuffer buf) throws ProtocolException {
        if (buf.remaining() < 2) {
            throw new ProtocolException("Truncated str16 length prefix");
        }
        int len = Short.toUnsignedInt(buf.getShort());
        if (buf.remaining() < len) {
            throw new ProtocolException("Truncated str16 body: expected " + len + ", remaining " + buf.remaining());
        }
        byte[] bytes = new byte[len];
        buf.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeStrList(ByteArrayOutputStream out, List<String> items) throws ProtocolException {
        int count = items == null ? 0 : items.size();
        if (count > 65535) {
            throw new ProtocolException("List exceeds uint16 max count: " + count);
        }
        out.write((count >>> 8) & 0xFF);
        out.write(count & 0xFF);
        if (items != null) {
            for (String item : items) {
                writeStr16(out, item);
            }
        }
    }

    private static List<String> readStrList(ByteBuffer buf) throws ProtocolException {
        if (buf.remaining() < 2) {
            throw new ProtocolException("Truncated string list count");
        }
        int count = Short.toUnsignedInt(buf.getShort());
        List<String> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(readStr16(buf));
        }
        return list;
    }

    private static void writeLongList(ByteArrayOutputStream out, List<Long> items) throws ProtocolException {
        int count = items == null ? 0 : items.size();
        if (count > 65535) {
            throw new ProtocolException("List exceeds uint16 max count: " + count);
        }
        out.write((count >>> 8) & 0xFF);
        out.write(count & 0xFF);
        if (items != null) {
            for (Long item : items) {
                writeLong(out, item == null ? 0L : item);
            }
        }
    }

    private static List<Long> readLongList(ByteBuffer buf) throws ProtocolException {
        if (buf.remaining() < 2) {
            throw new ProtocolException("Truncated int64 list count");
        }
        int count = Short.toUnsignedInt(buf.getShort());
        List<Long> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(readLong(buf));
        }
        return list;
    }

    private static void writeLong(ByteArrayOutputStream out, long v) {
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v);
        out.writeBytes(b.array());
    }

    private static long readLong(ByteBuffer buf) throws ProtocolException {
        if (buf.remaining() < 8) {
            throw new ProtocolException("Truncated int64 field");
        }
        return buf.getLong();
    }

    private static void writeDouble(ByteArrayOutputStream out, double v) {
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putDouble(v);
        out.writeBytes(b.array());
    }

    private static double readDouble(ByteBuffer buf) throws ProtocolException {
        if (buf.remaining() < 8) {
            throw new ProtocolException("Truncated float64 field");
        }
        return buf.getDouble();
    }
}
