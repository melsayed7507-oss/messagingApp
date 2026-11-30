package com.team.chat.protocol;

/**
 * Thrown when an incoming application-layer frame fails syntax, framing, or integrity checks.
 */
public class ProtocolException extends Exception {
    public ProtocolException(String message) {
        super(message);
    }

    public ProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
