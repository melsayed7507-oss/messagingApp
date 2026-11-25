package com.team.chat;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class ChatHandler extends TextWebSocketHandler {

    private final ObjectMapper mapper = new ObjectMapper();

    // username -> that user's open connection
    private final Map<String, WebSocketSession> users = new ConcurrentHashMap<>();

    // connection id -> username (so we know who left when a socket closes)
    private final Map<String, String> sessionToUser = new ConcurrentHashMap<>();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        System.out.println("[+] Connected: " + session.getRemoteAddress());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        JsonNode msg;
        try {
            msg = mapper.readTree(message.getPayload());
        } catch (Exception e) {
            return; // ignore anything that isn't valid JSON
        }

        String type = msg.path("type").asText();

        if (type.equals("login")) {
            String name = msg.path("from").asText();
            users.put(name, session);
            sessionToUser.put(session.getId(), name);
            System.out.println(name + " logged in | online: " + users.size());
            broadcastUsers();
        } else if (type.equals("message")) {
            WebSocketSession target = users.get(msg.path("to").asText());
            if (target != null) {
                // forward the message unchanged to the recipient
                send(target, message.getPayload());
            }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        System.out.println("[-] Disconnected: " + session.getRemoteAddress());
        String name = sessionToUser.remove(session.getId());
        if (name != null) {
            users.remove(name, session);
            System.out.println(name + " left | online: " + users.size());
            broadcastUsers();
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable ex) {
        // Handling errors here keeps one broken connection from affecting others
        System.out.println("Socket error: " + ex.getMessage());
    }

    // Send the list of online usernames to everyone
    private void broadcastUsers() {
        ObjectNode out = mapper.createObjectNode();
        out.put("type", "users");
        ArrayNode list = out.putArray("body");
        for (String name : users.keySet()) {
            list.add(name);
        }
        String json = out.toString();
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
        } catch (IOException e) {
            System.out.println("Send failed: " + e.getMessage());
        }
    }
}