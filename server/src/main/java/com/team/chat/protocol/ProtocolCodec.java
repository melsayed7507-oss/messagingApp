package com.team.chat.protocol;

import org.springframework.web.socket.WebSocketMessage;

/**
 * Encapsulates wire-level encoding and decoding for an application-layer messaging protocol.
 */
public interface ProtocolCodec {

    ProtocolType protocol();

    default ChatPacket decodeText(String payload) throws ProtocolException {
        throw new ProtocolException(protocol().getDisplayName() + " does not accept text frames");
    }

    default ChatPacket decodeBinary(byte[] payload) throws ProtocolException {
        throw new ProtocolException(protocol().getDisplayName() + " does not accept binary frames");
    }

    WebSocketMessage<?> encode(ChatPacket packet) throws ProtocolException;
}
