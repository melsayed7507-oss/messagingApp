package com.team.chat.service;

import com.team.chat.auth.AuthService;
import com.team.chat.metrics.MetricsService;
import com.team.chat.protocol.BinaryProtocolCodec;
import com.team.chat.protocol.ChatPacket;
import com.team.chat.protocol.JsonProtocolCodec;
import com.team.chat.protocol.ProtocolCodec;
import com.team.chat.protocol.ProtocolException;
import com.team.chat.protocol.ProtocolType;
import com.team.chat.storage.DatabaseService;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Core protocol-agnostic messaging service preserving Phase 3 reliability
 * (acks, sequence-based offline replay, deduplication) across both protocols,
 * backed by SQLite persistence and multi-device session sync (Phase 6).
 */
@Service
public class ChatService {

    private final Map<ProtocolType, ProtocolCodec> codecs = new EnumMap<>(ProtocolType.class);
    private final MetricsService metricsService;
    private final DatabaseService databaseService;
    private final AuthService authService;

    // username -> all active connections for that user (supports multiple simultaneous devices)
    private final Map<String, Set<ClientConnection>> userSessions = new ConcurrentHashMap<>();

    // session id -> username
    private final Map<String, String> sessionToUser = new ConcurrentHashMap<>();

    // every username that has registered or logged in
    private final Set<String> knownUsers = ConcurrentHashMap.newKeySet();

    // username -> when their last device disconnected (for "last seen"); kept in memory only
    private final Map<String, Long> lastSeenAt = new ConcurrentHashMap<>();

    private record ClientConnection(WebSocketSession session, ProtocolCodec codec) {
    }

    public ChatService(JsonProtocolCodec jsonCodec,
                       BinaryProtocolCodec binaryCodec,
                       MetricsService metricsService,
                       DatabaseService databaseService,
                       AuthService authService) {
        this.codecs.put(ProtocolType.JSON, jsonCodec);
        this.codecs.put(ProtocolType.BINARY, binaryCodec);
        this.metricsService = metricsService;
        this.databaseService = databaseService;
        this.authService = authService;
    }

    @PostConstruct
    public void loadKnownUsersFromDb() {
        knownUsers.addAll(databaseService.listAllKnownUsernames());
    }

    public void registerKnownUser(String username) {
        if (username != null && !username.isBlank() && knownUsers.add(username.trim())) {
            broadcastUsers();
        }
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
            case "typing", "read" -> relayLive(session, packet);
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

        // Authenticate registered accounts using the session token passed in the WS query string (?token=...)
        String token = extractQueryParam(session.getUri(), "token");
        Optional<String> tokenUser = authService.resolveToken(token);
        if (authService.isRegisteredUser(name)) {
            if (tokenUser.isEmpty() || !tokenUser.get().equals(name)) {
                System.out.println("Rejected unauthenticated WS login for registered user: " + name);
                try {
                    session.close(CloseStatus.POLICY_VIOLATION);
                } catch (Exception ignored) {
                }
                return;
            }
        }

        long lastSeen = packet.getLastSeen();
        knownUsers.add(name);

        Set<ClientConnection> sessions = userSessions.computeIfAbsent(name, k -> ConcurrentHashMap.newKeySet());
        sessions.removeIf(c -> c.session().getId().equals(session.getId()) || !c.session().isOpen());
        sessions.add(new ClientConnection(session, codec));
        sessionToUser.put(session.getId(), name);
        metricsService.setUserOnline(name, codec.protocol());

        List<ChatPacket> missed = databaseService.getMissedMessages(name, lastSeen);
        int replayed = 0;
        for (ChatPacket stored : missed) {
            int sentBytes = send(session, codec, stored);
            if (sentBytes > 0) {
                metricsService.recordOutboundChatMessage(codec.protocol(), sentBytes, true);
            }
            replayed++;
        }

        System.out.println(name + " logged in [" + codec.protocol().getDisplayName()
                + "] | devices: " + sessions.size()
                + " | online users: " + userSessions.size()
                + " | replayed " + replayed + " missed message(s)");
        broadcastUsers();
    }

    private void handleChatMessage(WebSocketSession session,
                                   ProtocolCodec senderCodec,
                                   ChatPacket packet,
                                   int inboundWireBytes,
                                   long startNanos) {
        String sender = sessionToUser.get(session.getId());
        String to = packet.getTo() == null ? "" : packet.getTo().trim();
        String id = packet.getId() == null ? "" : packet.getId().trim();
        if (sender == null || to.isEmpty() || id.isEmpty()) {
            return;
        }

        DatabaseService.StoreResult stored = databaseService.saveMessageIfNew(sender, packet);
        if (stored.inserted()) {
            ChatPacket canonical = stored.canonical();
            // Server log of every accepted message body: with encryption on, this shows only ciphertext (enc:...)
            System.out.println("[msg] " + sender + " -> " + to + " | body: " + canonical.getBody());
            metricsService.recordInboundChatMessage(senderCodec.protocol(), inboundWireBytes);

            // Deliver to all active sessions of the recipient (supports multi-device)
            Set<ClientConnection> targets = userSessions.get(to);
            if (targets != null) {
                for (ClientConnection target : targets) {
                    int outBytes = send(target.session(), target.codec(), canonical);
                    if (outBytes > 0) {
                        metricsService.recordOutboundChatMessage(target.codec().protocol(), outBytes, false);
                    }
                }
            }

            // Also sync sent message to the sender's OTHER active devices (if logged in on >1 device)
            if (!to.equals(sender)) {
                Set<ClientConnection> senderDevices = userSessions.get(sender);
                if (senderDevices != null && senderDevices.size() > 1) {
                    for (ClientConnection dev : senderDevices) {
                        if (!dev.session().getId().equals(session.getId())) {
                            send(dev.session(), dev.codec(), canonical);
                        }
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

    // Typing indicators and read receipts: forwarded straight to the recipient's open devices (each in its
    // own protocol). Not stored, not acked, not replayed: if the recipient is offline the signal is dropped
    // (for read receipts the reader's phone sends it again when the other person comes back online).
    private void relayLive(WebSocketSession session, ChatPacket packet) {
        String sender = sessionToUser.get(session.getId());
        String to = packet.getTo() == null ? "" : packet.getTo().trim();
        if (sender == null || to.isEmpty() || to.equals(sender)) {
            return;
        }
        Set<ClientConnection> targets = userSessions.get(to);
        if (targets == null) {
            return;
        }
        // sender comes from the session, not the packet, so nobody can fake someone else
        ChatPacket live = "read".equals(packet.getType())
                ? ChatPacket.read(sender, to, packet.getId())
                : ChatPacket.typing(sender, to);
        for (ClientConnection target : targets) {
            send(target.session(), target.codec(), live);
        }
    }

    public void handleDisconnect(WebSocketSession session) {
        String name = sessionToUser.remove(session.getId());
        if (name == null) {
            return;
        }
        Set<ClientConnection> sessions = userSessions.get(name);
        if (sessions != null) {
            sessions.removeIf(c -> c.session().getId().equals(session.getId()) || !c.session().isOpen());
            if (sessions.isEmpty()) {
                userSessions.remove(name, sessions);
                lastSeenAt.put(name, System.currentTimeMillis());
                metricsService.setUserOffline(name);
                System.out.println(name + " left | online users: " + userSessions.size());
                broadcastUsers();
            } else {
                // Keep user online using one of their remaining active sessions' protocol
                ClientConnection remaining = sessions.iterator().next();
                metricsService.setUserOnline(name, remaining.codec().protocol());
                System.out.println(name + " closed one device (" + sessions.size() + " remaining)");
            }
        }
    }

    private void broadcastUsers() {
        List<String> all = new ArrayList<>(new TreeSet<>(knownUsers));
        List<Long> seen = new ArrayList<>(all.size());
        for (String user : all) {
            seen.add(userSessions.containsKey(user) ? 0L : lastSeenAt.getOrDefault(user, 0L));
        }
        ChatPacket usersPacket = ChatPacket.users(new ArrayList<>(userSessions.keySet()), all, seen);
        for (Set<ClientConnection> sessions : userSessions.values()) {
            for (ClientConnection conn : sessions) {
                send(conn.session(), conn.codec(), usersPacket);
            }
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

    private static String extractQueryParam(URI uri, String key) {
        if (uri == null || uri.getRawQuery() == null) {
            return null;
        }
        for (String pair : uri.getRawQuery().split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }
}
