package com.team.chat.protocol;

/**
 * Supported application-layer protocols over WebSocket.
 */
public enum ProtocolType {
    JSON("Protocol 1: JSON", "/ws"),
    BINARY("Protocol 2: CHATBIN v1", "/ws-bin");

    private final String displayName;
    private final String endpoint;

    ProtocolType(String displayName, String endpoint) {
        this.displayName = displayName;
        this.endpoint = endpoint;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getEndpoint() {
        return endpoint;
    }
}
