package com.team.chat;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

@Component
public class ChatHandler extends TextWebSocketHandler {

    // Runs when a phone opens a WebSocket connection
    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        System.out.println("[+] Connected: " + session.getRemoteAddress());
    }

    // Runs whenever a phone sends a message; we echo it back
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        System.out.println("Received: " + message.getPayload());
        session.sendMessage(new TextMessage("Echo: " + message.getPayload()));
    }

    // Runs when a phone disconnects (closed tab, lost Wi-Fi, etc.)
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        System.out.println("[-] Disconnected: " + session.getRemoteAddress());
    }

    // Handling errors here keeps one broken connection from affecting other clients
    @Override
    public void handleTransportError(WebSocketSession session, Throwable ex) {
        System.out.println("Socket error: " + ex.getMessage());
    }
}
