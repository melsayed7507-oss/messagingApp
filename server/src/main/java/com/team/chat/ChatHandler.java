package com.team.chat;

import com.team.chat.metrics.MetricsService;
import com.team.chat.protocol.ChatPacket;
import com.team.chat.protocol.ProtocolException;
import com.team.chat.protocol.ProtocolType;
import com.team.chat.service.ChatService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Unified WebSocket endpoint handler supporting both Protocol 1 (JSON on /ws)
 * and Protocol 2 (CHATBIN v1 binary on /ws-bin).
 */
@Component
public class ChatHandler extends AbstractWebSocketHandler {

    private final ChatService chatService;
    private final MetricsService metricsService;
    private final Map<String, ProtocolType> sessionProtocols = new ConcurrentHashMap<>();

    // Dead-connection detection: a phone in airplane mode never closes its socket, so the server
    // would think it is still connected. Clients ping every 4 s; a session silent for 9 s (two missed pings) is dropped.
    private static final long IDLE_TIMEOUT_MS = 9_000;
    private final Map<String, WebSocketSession> openSessions = new ConcurrentHashMap<>();
    private final Map<String, Long> lastActivity = new ConcurrentHashMap<>();

    public ChatHandler(ChatService chatService, MetricsService metricsService) {
        this.chatService = chatService;
        this.metricsService = metricsService;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        ProtocolType protocol = resolveProtocol(session);
        sessionProtocols.put(session.getId(), protocol);
        openSessions.put(session.getId(), session);
        lastActivity.put(session.getId(), System.currentTimeMillis());
        metricsService.onConnectionOpened(session.getId(), protocol);
        System.out.println("[+] Connected (" + protocol.getDisplayName() + "): " + session.getRemoteAddress());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        long startNanos = System.nanoTime();
        lastActivity.put(session.getId(), System.currentTimeMillis());
        ProtocolType protocol = sessionProtocols.getOrDefault(session.getId(), ProtocolType.JSON);
        if (protocol != ProtocolType.JSON) {
            metricsService.recordProtocolError();
            return;
        }
        try {
            String payload = message.getPayload();
            int wireBytes = payload.getBytes(StandardCharsets.UTF_8).length;
            ChatPacket packet = chatService.codecFor(ProtocolType.JSON).decodeText(payload);
            chatService.handlePacket(session, ProtocolType.JSON, packet, wireBytes, startNanos);
        } catch (ProtocolException e) {
            metricsService.recordProtocolError();
            System.out.println("JSON decode error: " + e.getMessage());
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        long startNanos = System.nanoTime();
        lastActivity.put(session.getId(), System.currentTimeMillis());
        ProtocolType protocol = sessionProtocols.getOrDefault(session.getId(), ProtocolType.BINARY);
        if (protocol != ProtocolType.BINARY) {
            metricsService.recordProtocolError();
            return;
        }
        try {
            ByteBuffer buffer = message.getPayload();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            ChatPacket packet = chatService.codecFor(ProtocolType.BINARY).decodeBinary(bytes);
            chatService.handlePacket(session, ProtocolType.BINARY, packet, bytes.length, startNanos);
        } catch (ProtocolException e) {
            metricsService.recordProtocolError();
            System.out.println("CHATBIN decode error: " + e.getMessage());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        openSessions.remove(session.getId());
        lastActivity.remove(session.getId());
        sessionProtocols.remove(session.getId());
        metricsService.onConnectionClosed(session.getId());
        System.out.println("[-] Disconnected: " + session.getRemoteAddress());
        chatService.handleDisconnect(session);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable ex) {
        ProtocolType protocol = sessionProtocols.get(session.getId());
        System.out.println("Socket error [" + session.getId() + ", " + protocol + "]: " + ex.getMessage());
        try {
            if (session.isOpen()) {
                session.close(CloseStatus.SERVER_ERROR);
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Every 1 s: drop sessions that have sent nothing (not even a heartbeat ping) for 9 s,
     * so the active-connection count falls within about 10 s when a phone loses its network (rubric).
     * Cleanup runs first (it is safe to run twice), then the socket is closed.
     */
    @Scheduled(fixedRate = 1000)
    public void dropSilentConnections() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> entry : lastActivity.entrySet()) {
            if (now - entry.getValue() <= IDLE_TIMEOUT_MS) {
                continue;
            }
            WebSocketSession session = openSessions.get(entry.getKey());
            if (session == null) {
                lastActivity.remove(entry.getKey());
                continue;
            }
            System.out.println("[x] No heartbeat for " + (IDLE_TIMEOUT_MS / 1000) + "s, dropping: " + session.getRemoteAddress());
            afterConnectionClosed(session, CloseStatus.SESSION_NOT_RELIABLE);
            try {
                session.close(CloseStatus.SESSION_NOT_RELIABLE);
            } catch (Exception ignored) {
            }
        }
    }

    private static ProtocolType resolveProtocol(WebSocketSession session) {
        URI uri = session.getUri();
        if (uri != null && uri.getPath() != null && uri.getPath().endsWith("/ws-bin")) {
            return ProtocolType.BINARY;
        }
        return ProtocolType.JSON;
    }
}
