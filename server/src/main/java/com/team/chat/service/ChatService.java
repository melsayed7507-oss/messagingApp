package com.team.chat.service;

import com.team.chat.metrics.MetricsService;
import com.team.chat.protocol.BinaryProtocolCodec;
import com.team.chat.protocol.ChatPacket;
import com.team.chat.protocol.JsonProtocolCodec;
import com.team.chat.protocol.ProtocolCodec;
import com.team.chat.protocol.ProtocolException;
import com.team.chat.protocol.ProtocolType;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Core protocol-agnostic messaging service preserving Phase 3 reliability
 * (acks, sequence-based offline replay, deduplication) across both protocols.
 */
@Service
public class ChatService {

    private final Map<ProtocolType, ProtocolCodec> codecs = new EnumMap<>(ProtocolType.class);
    private final MetricsService metricsService;

    // username -> active connection (WebSocketSession + active ProtocolType)
    private final Map<String, ClientConnection> users = new ConcurrentHashMap<>();

    // session id -> username
    private final Map<String, String> sessionToUser = new ConcurrentHashMap<>();

    // every username that has ever logged in
    private final Set<String> knownUsers = ConcurrentHashMap.newKeySet();

    // username -> stored messages waiting for / delivered to that user
    private final Map<String, Inbox> inboxes = new ConcurrentHashMap<>();

    // "sender|messageId" of every message already stored (dedupe)
    private final Set<String> seenIds = ConcurrentHashMap.newKeySet();

    private record ClientConnection(WebSocketSession session, ProtocolCodec codec) {
    }

    private static class Inbox {
        long counter = 0;
        final List<ChatPacket> messages = new ArrayList<>();
    }

    public ChatService(JsonProtocolCodec jsonCodec,
                       BinaryProtocolCodec binaryCodec,
                       MetricsService metricsService) {
        this.codecs.put(ProtocolType.JSON, jsonCodec);
        this.codecs.put(ProtocolType.BINARY, binaryCodec);
        this.metricsService = metricsService;
    }

    public ProtocolCodec codecFor(ProtocolType protocol) {
        return codecs.get(protocol);
    }

    public void handlePacket(WebSocketSession session,
                             ProtocolType protocol,
                             ChatPacket packet,
                             int inboundWireBytes,
                             long startNanos) {
        if (packet == null || packet.getType() == null) {
            return;
        }
        ProtocolCodec codec = codecFor(protocol);
        switch (packet.getType()) {
            case "ping" -> handlePing(session, codec, packet);
            case "login" -> handleLogin(session, codec, packet);
            case "message" -> handleChatMessage(session, codec, packet, inboundWireBytes, startNanos);
            default -> { }
        }
    }

    private void handlePing(WebSocketSession session, ProtocolCodec codec, ChatPacket packet) {
        metricsService.recordClientRtt(codec.protocol(), packet.getLastMsgRttMs(), packet.getLastPingRttMs());
        send(session, codec, ChatPacket.pong(packet.getClientTs()));
    }

    private void handleLogin(WebSocketSession session, ProtocolCodec codec, ChatPacket packet) {
        String name = packet.getFrom() == null ? "" : packet.getFrom().trim();
        if (name.isEmpty()) {
            return;
        }
        long lastSeen = packet.getLastSeen();

        knownUsers.add(name);
        Inbox inbox = inboxes.computeIfAbsent(name, k -> new Inbox());

        synchronized (inbox) {
            users.put(name, new ClientConnection(session, codec));
            sessionToUser.put(session.getId(), name);
            metricsService.setUserOnline(name, codec.protocol());

            int replayed = 0;
            for (ChatPacket stored : inbox.messages) {
                if (stored.getSeq() > lastSeen) {
                    int sentBytes = send(session, codec, stored);
                    if (sentBytes > 0) {
                        metricsService.recordOutboundChatMessage(codec.protocol(), sentBytes, true);
                    }
                    replayed++;
                }
            }
            System.out.println(name + " logged in [" + codec.protocol().getDisplayName()
                    + "] | online: " + users.size()
                    + " | replayed " + replayed + " missed message(s)");
        }
        broadcastUsers();
    }

    private void handleChatMessage(WebSocketSession session,
                                   ProtocolCodec senderCodec,
                                   ChatPacket packet,
                                   int inboundWireBytes,
                                   long startNanos) {
        String sender = sessionToUser.get(session.getId());
        String to = packet.getTo() == null ? "" : packet.getTo();
        String id = packet.getId() == null ? "" : packet.getId();
        if (sender == null || to.isEmpty() || id.isEmpty()) {
            return;
        }

        if (seenIds.add(sender + "|" + id)) {
            metricsService.recordInboundChatMessage(senderCodec.protocol(), inboundWireBytes);

            Inbox inbox = inboxes.computeIfAbsent(to, k -> new Inbox());
            synchronized (inbox) {
                ChatPacket canonical = packet.copyForDelivery(sender, ++inbox.counter);
                inbox.messages.add(canonical);

                ClientConnection target = users.get(to);
                if (target != null) {
                    int outBytes = send(target.session(), target.codec(), canonical);
                    if (outBytes > 0) {
                        metricsService.recordOutboundChatMessage(target.codec().protocol(), outBytes, false);
                    }
                }
            }
        } else {
            metricsService.recordDuplicateIgnored();
            System.out.println("Duplicate ignored: " + id);
        }

        // Always ack in the sender's current protocol, even for duplicates, so resends stop
        send(session, senderCodec, ChatPacket.ack(id));
        metricsService.recordAckSent();
        metricsService.recordServerProcessingNanos(System.nanoTime() - startNanos);
    }

    public void handleDisconnect(WebSocketSession session) {
        String name = sessionToUser.remove(session.getId());
        if (name == null) {
            return;
        }
        ClientConnection existing = users.get(name);
        // Only remove if this closed session is still the user's active connection
        if (existing != null && existing.session().getId().equals(session.getId()) && users.remove(name, existing)) {
            metricsService.setUserOffline(name);
            System.out.println(name + " left | online: " + users.size());
            broadcastUsers();
        }
    }

    private void broadcastUsers() {
        ChatPacket usersPacket = ChatPacket.users(
                new ArrayList<>(users.keySet()),
                new ArrayList<>(new TreeSet<>(knownUsers))
        );
        for (ClientConnection conn : users.values()) {
            send(conn.session(), conn.codec(), usersPacket);
        }
    }

    private int send(WebSocketSession session, ProtocolCodec codec, ChatPacket packet) {
        try {
            WebSocketMessage<?> msg = codec.encode(packet);
            int wireBytes = messageByteLength(msg);
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(msg);
                    return wireBytes;
                }
            }
        } catch (ProtocolException e) {
            metricsService.recordProtocolError();
            System.out.println("Encode failed (" + codec.protocol() + "): " + e.getMessage());
        } catch (Exception e) {
            System.out.println("Send failed: " + e.getMessage());
        }
        return 0;
    }

    private static int messageByteLength(WebSocketMessage<?> msg) {
        if (msg instanceof TextMessage tm) {
            return tm.getPayload().getBytes(StandardCharsets.UTF_8).length;
        }
        if (msg instanceof BinaryMessage bm) {
            return bm.getPayloadLength();
        }
        return msg.getPayloadLength();
    }
}
