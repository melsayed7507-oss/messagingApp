package com.team.chat;

import com.team.chat.protocol.BinaryProtocolCodec;
import com.team.chat.protocol.ChatPacket;
import com.team.chat.protocol.JsonProtocolCodec;
import com.team.chat.protocol.ProtocolException;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;

import java.nio.ByteBuffer;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BinaryProtocolCodecTest {

    private final BinaryProtocolCodec binaryCodec = new BinaryProtocolCodec();
    private final JsonProtocolCodec jsonCodec = new JsonProtocolCodec();

    @Test
    void roundTripAllPacketTypes() throws Exception {
        ChatPacket login = new ChatPacket();
        login.setType("login");
        login.setFrom("ali");
        login.setLastSeen(42L);
        ChatPacket decodedLogin = roundTripBinary(login);
        assertEquals("login", decodedLogin.getType());
        assertEquals("ali", decodedLogin.getFrom());
        assertEquals(42L, decodedLogin.getLastSeen());

        ChatPacket msg = new ChatPacket();
        msg.setType("message");
        msg.setId("1700000000000-xyz");
        msg.setFrom("ali");
        msg.setTo("sara");
        msg.setTimestamp(1700000000123L);
        msg.setSeq(7L);
        msg.setBody("Hello 🌍 مرحبا");
        ChatPacket decodedMsg = roundTripBinary(msg);
        assertEquals("message", decodedMsg.getType());
        assertEquals("1700000000000-xyz", decodedMsg.getId());
        assertEquals("ali", decodedMsg.getFrom());
        assertEquals("sara", decodedMsg.getTo());
        assertEquals(1700000000123L, decodedMsg.getTimestamp());
        assertEquals(7L, decodedMsg.getSeq());
        assertEquals("Hello 🌍 مرحبا", decodedMsg.getBody());

        ChatPacket ack = ChatPacket.ack("1700000000000-xyz");
        ChatPacket decodedAck = roundTripBinary(ack);
        assertEquals("ack", decodedAck.getType());
        assertEquals("1700000000000-xyz", decodedAck.getId());

        ChatPacket users = ChatPacket.users(List.of("ali", "sara"), List.of("ali", "omar", "sara"));
        ChatPacket decodedUsers = roundTripBinary(users);
        assertEquals("users", decodedUsers.getType());
        assertEquals(List.of("ali", "sara"), decodedUsers.getOnline());
        assertEquals(List.of("ali", "omar", "sara"), decodedUsers.getAll());

        ChatPacket ping = new ChatPacket();
        ping.setType("ping");
        ping.setClientTs(1700000000999L);
        ping.setLastMsgRttMs(4.25);
        ping.setLastPingRttMs(1.5);
        ChatPacket decodedPing = roundTripBinary(ping);
        assertEquals("ping", decodedPing.getType());
        assertEquals(1700000000999L, decodedPing.getClientTs());
        assertEquals(4.25, decodedPing.getLastMsgRttMs(), 0.0001);
        assertEquals(1.5, decodedPing.getLastPingRttMs(), 0.0001);

        ChatPacket pong = ChatPacket.pong(1700000000999L);
        ChatPacket decodedPong = roundTripBinary(pong);
        assertEquals("pong", decodedPong.getType());
        assertEquals(1700000000999L, decodedPong.getClientTs());

        ChatPacket typing = ChatPacket.typing("ali", "sara");
        ChatPacket decodedTyping = roundTripBinary(typing);
        assertEquals("typing", decodedTyping.getType());
        assertEquals("ali", decodedTyping.getFrom());
        assertEquals("sara", decodedTyping.getTo());
        TextMessage typingJson = (TextMessage) jsonCodec.encode(typing);
        ChatPacket decodedTypingJson = jsonCodec.decodeText(typingJson.getPayload());
        assertEquals("typing", decodedTypingJson.getType());
        assertEquals("ali", decodedTypingJson.getFrom());
        assertEquals("sara", decodedTypingJson.getTo());

        ChatPacket read = ChatPacket.read("sara", "ali", "1700000000000-xyz");
        ChatPacket decodedRead = roundTripBinary(read);
        assertEquals("read", decodedRead.getType());
        assertEquals("sara", decodedRead.getFrom());
        assertEquals("ali", decodedRead.getTo());
        assertEquals("1700000000000-xyz", decodedRead.getId());
        TextMessage readJson = (TextMessage) jsonCodec.encode(read);
        assertEquals("1700000000000-xyz", jsonCodec.decodeText(readJson.getPayload()).getId());

        ChatPacket usersSeen = ChatPacket.users(List.of("ali"), List.of("ali", "sara"), List.of(0L, 1700000000555L));
        assertEquals(List.of(0L, 1700000000555L), roundTripBinary(usersSeen).getLastSeenAt());
        TextMessage usersJson = (TextMessage) jsonCodec.encode(usersSeen);
        assertEquals(List.of(0L, 1700000000555L), jsonCodec.decodeText(usersJson.getPayload()).getLastSeenAt());
    }

    @Test
    void binaryIsSmallerThanJsonForTypicalChatMessage() throws Exception {
        ChatPacket msg = new ChatPacket();
        msg.setType("message");
        msg.setId("1700000000000-abc12");
        msg.setFrom("ali");
        msg.setTo("sara");
        msg.setTimestamp(1700000000000L);
        msg.setSeq(1L);
        msg.setBody("hello");

        BinaryMessage bin = (BinaryMessage) binaryCodec.encode(msg);
        TextMessage json = (TextMessage) jsonCodec.encode(msg);
        assertTrue(bin.getPayloadLength() < json.getPayloadLength(),
                "Expected CHATBIN (" + bin.getPayloadLength() + "B) < JSON (" + json.getPayloadLength() + "B)");
    }

    @Test
    void rejectsCorruptedMagicVersionLengthAndCrc() throws Exception {
        ChatPacket ack = ChatPacket.ack("msg-1");
        byte[] valid = toBytes((BinaryMessage) binaryCodec.encode(ack));

        byte[] badMagic = valid.clone();
        badMagic[0] = 0x00;
        assertThrows(ProtocolException.class, () -> binaryCodec.decodeBinary(badMagic));

        byte[] badVersion = valid.clone();
        badVersion[2] = 0x09;
        assertThrows(ProtocolException.class, () -> binaryCodec.decodeBinary(badVersion));

        byte[] badCrc = valid.clone();
        badCrc[badCrc.length - 1] ^= 0xFF;
        assertThrows(ProtocolException.class, () -> binaryCodec.decodeBinary(badCrc));

        byte[] truncated = new byte[valid.length - 1];
        System.arraycopy(valid, 0, truncated, 0, truncated.length);
        assertThrows(ProtocolException.class, () -> binaryCodec.decodeBinary(truncated));
    }

    private ChatPacket roundTripBinary(ChatPacket packet) throws Exception {
        BinaryMessage msg = (BinaryMessage) binaryCodec.encode(packet);
        return binaryCodec.decodeBinary(toBytes(msg));
    }

    private static byte[] toBytes(BinaryMessage msg) {
        ByteBuffer buf = msg.getPayload();
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return bytes;
    }
}
