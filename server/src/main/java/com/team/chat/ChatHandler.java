package com.team.chat;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ChatHandler extends TextWebSocketHandler {

    private final ObjectMapper mapper = new ObjectMapper();

    // username -> that user's current open connection
    private final Map<String, WebSocketSession> users = new ConcurrentHashMap<>();

    // connection id -> username (so we know who sent a message / who left)
    private final Map<String, String> sessionToUser = new ConcurrentHashMap<>();

    // every username that has ever logged in (shown as contacts, even when offline)
    private final Set<String> knownUsers = ConcurrentHashMap.newKeySet();

    // username -> stored messages waiting for / delivered to that user
    private final Map<String, Inbox> inboxes = new ConcurrentHashMap<>();

    // "sender|messageId" of every message already stored: this prevents duplicates
    private final Set<String> seenIds = ConcurrentHashMap.newKeySet();

    // One inbox per recipient. All access happens inside synchronized(inbox).
    private static class Inbox {
        long counter = 0;                                   // last sequence number given out
        final List<Map<String, Object>> messages = new ArrayList<>();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        System.out.println("[+] Connected: " + session.getRemoteAddress());
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        Map<String, Object> msg;
        try {
            msg = mapper.readValue(message.getPayload(), Map.class);
        } catch (Exception e) {
            return; // ignore anything that isn't a valid JSON object
        }

        String type = str(msg.get("type"));
        switch (type) {
            case "ping" -> send(session, "{\"type\":\"pong\"}"); // heartbeat reply
            case "login" -> handleLogin(session, msg);
            case "message" -> handleChatMessage(session, msg);
            default -> { }
        }
    }

    // A user logs in (or logs back in after a drop): register them, then replay missed messages
    private void handleLogin(WebSocketSession session, Map<String, Object> msg) {
        String name = str(msg.get("from")).trim();
        if (name.isEmpty()) return;
        long lastSeen = toLong(msg.get("lastSeen"));

        knownUsers.add(name);
        Inbox inbox = inboxes.computeIfAbsent(name, k -> new Inbox());

        // Registering and replaying happen under the same lock that live delivery uses,
        // so a message can never slip in between and get lost or arrive out of order.
        synchronized (inbox) {
            users.put(name, session);
            sessionToUser.put(session.getId(), name);
            int replayed = 0;
            for (Map<String, Object> m : inbox.messages) {
                if (toLong(m.get("seq")) > lastSeen) {
                    send(session, toJson(m));
                    replayed++;
                }
            }
            System.out.println(name + " logged in | online: " + users.size()
                    + " | replayed " + replayed + " missed message(s)");
        }
        broadcastUsers();
    }

    // A user sends a chat message
    private void handleChatMessage(WebSocketSession session, Map<String, Object> msg) {
        String sender = sessionToUser.get(session.getId());
        String to = str(msg.get("to"));
        String id = str(msg.get("id"));
        if (sender == null || to.isEmpty() || id.isEmpty()) return;

        // seenIds.add returns false if this exact message was already stored (a resend)
        if (seenIds.add(sender + "|" + id)) {
            Map<String, Object> out = new LinkedHashMap<>(msg);
            out.put("from", sender); // never trust the "from" the client typed
            Inbox inbox = inboxes.computeIfAbsent(to, k -> new Inbox());
            synchronized (inbox) {
                out.put("seq", ++inbox.counter);
                inbox.messages.add(out);               // store first, so nothing is lost
                WebSocketSession target = users.get(to);
                if (target != null) {
                    send(target, toJson(out));         // deliver now if they are online
                }
            }
        } else {
            System.out.println("Duplicate ignored: " + id);
        }

        // Always ack, even for duplicates, so the sender stops resending
        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("type", "ack");
        ack.put("id", id);
        send(session, toJson(ack));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        System.out.println("[-] Disconnected: " + session.getRemoteAddress());
        String name = sessionToUser.remove(session.getId());
        // remove(name, session) only succeeds if this was still the user's current connection
        if (name != null && users.remove(name, session)) {
            System.out.println(name + " left | online: " + users.size());
            broadcastUsers();
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable ex) {
        // Handling errors here keeps one broken connection from affecting others
        System.out.println("Socket error: " + ex.getMessage());
    }

    // Tell everyone who is online and who is known
    private void broadcastUsers() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "users");
        out.put("online", new ArrayList<>(users.keySet()));
        out.put("all", new ArrayList<>(new TreeSet<>(knownUsers)));
        String json = toJson(out);
        for (WebSocketSession s : users.values()) {
            send(s, json);
        }
    }

    // synchronized: Spring doesn't allow two threads to write to one socket at once
    private void send(WebSocketSession s, String payload) {
        try {
            synchronized (s) {
                if (s.isOpen()) {
                    s.sendMessage(new TextMessage(payload));
                }
            }
        } catch (Exception e) {
            System.out.println("Send failed: " + e.getMessage());
        }
    }

    private String toJson(Object o) {
        return mapper.writeValueAsString(o);
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }

    private static long toLong(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : 0;
    }
}