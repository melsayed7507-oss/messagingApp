package com.team.chat.protocol;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Protocol 1 codec: human-readable UTF-8 JSON over WebSocket text frames.
 */
@Component
public class JsonProtocolCodec implements ProtocolCodec {

    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    public ProtocolType protocol() {
        return ProtocolType.JSON;
    }

    @Override
    @SuppressWarnings("unchecked")
    public ChatPacket decodeText(String payload) throws ProtocolException {
        if (payload == null || payload.isBlank()) {
            throw new ProtocolException("Empty JSON payload");
        }
        Map<String, Object> map;
        try {
            map = mapper.readValue(payload, Map.class);
        } catch (Exception e) {
            throw new ProtocolException("Invalid JSON payload", e);
        }
        if (map == null) {
            throw new ProtocolException("Null JSON object");
        }

        ChatPacket packet = new ChatPacket();
        String type = str(map.get("type"));
        if (type.isEmpty()) {
            throw new ProtocolException("Missing required 'type' field");
        }
        packet.setType(type);
        packet.setId(str(map.get("id")));
        packet.setFrom(str(map.get("from")));
        packet.setTo(str(map.get("to")));
        packet.setTimestamp(toLong(map.get("timestamp"), 0L));
        packet.setSeq(toLong(map.get("seq"), 0L));
        packet.setBody(str(map.get("body")));
        packet.setLastSeen(toLong(map.get("lastSeen"), 0L));
        packet.setClientTs(toLong(map.get("ts"), 0L));
        packet.setLastMsgRttMs(toDouble(map.get("lastMsgRttMs"), -1.0));
        packet.setLastPingRttMs(toDouble(map.get("lastPingRttMs"), -1.0));
        packet.setOnline(toStringList(map.get("online")));
        packet.setAll(toStringList(map.get("all")));
        packet.setLastSeenAt(toLongList(map.get("lastSeenAt")));
        return packet;
    }

    @Override
    public WebSocketMessage<?> encode(ChatPacket packet) throws ProtocolException {
        if (packet == null || packet.getType() == null || packet.getType().isEmpty()) {
            throw new ProtocolException("Cannot encode packet without type");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        String type = packet.getType();
        switch (type) {
            case "login" -> {
                out.put("type", "login");
                out.put("from", nonNull(packet.getFrom()));
                out.put("lastSeen", packet.getLastSeen());
            }
            case "message" -> {
                out.put("id", nonNull(packet.getId()));
                out.put("from", nonNull(packet.getFrom()));
                out.put("to", nonNull(packet.getTo()));
                out.put("type", "message");
                out.put("timestamp", packet.getTimestamp());
                out.put("body", nonNull(packet.getBody()));
                if (packet.getSeq() > 0) {
                    out.put("seq", packet.getSeq());
                }
            }
            case "ack" -> {
                out.put("type", "ack");
                out.put("id", nonNull(packet.getId()));
            }
            case "users" -> {
                out.put("type", "users");
                out.put("online", packet.getOnline());
                out.put("all", packet.getAll());
                out.put("lastSeenAt", packet.getLastSeenAt());
            }
            case "read" -> {
                out.put("type", "read");
                out.put("from", nonNull(packet.getFrom()));
                out.put("to", nonNull(packet.getTo()));
                out.put("id", nonNull(packet.getId()));
            }
            case "ping" -> {
                out.put("type", "ping");
                if (packet.getClientTs() > 0) {
                    out.put("ts", packet.getClientTs());
                }
                if (packet.getLastMsgRttMs() >= 0) {
                    out.put("lastMsgRttMs", packet.getLastMsgRttMs());
                }
                if (packet.getLastPingRttMs() >= 0) {
                    out.put("lastPingRttMs", packet.getLastPingRttMs());
                }
            }
            case "typing" -> {
                out.put("type", "typing");
                out.put("from", nonNull(packet.getFrom()));
                out.put("to", nonNull(packet.getTo()));
            }
            case "pong" -> {
                out.put("type", "pong");
                if (packet.getClientTs() > 0) {
                    out.put("ts", packet.getClientTs());
                }
            }
            default -> throw new ProtocolException("Unsupported packet type: " + type);
        }
        try {
            return new TextMessage(mapper.writeValueAsString(out));
        } catch (Exception e) {
            throw new ProtocolException("Failed to serialize JSON packet", e);
        }
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static long toLong(Object o, long fallback) {
        return o instanceof Number n ? n.longValue() : fallback;
    }

    private static double toDouble(Object o, double fallback) {
        return o instanceof Number n ? n.doubleValue() : fallback;
    }

    private static List<Long> toLongList(Object o) {
        if (!(o instanceof List<?> list)) {
            return List.of();
        }
        List<Long> result = new ArrayList<>(list.size());
        for (Object item : list) {
            result.add(item instanceof Number n ? n.longValue() : 0L);
        }
        return result;
    }

    private static List<String> toStringList(Object o) {
        if (!(o instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null) {
                result.add(item.toString());
            }
        }
        return result;
    }
}
