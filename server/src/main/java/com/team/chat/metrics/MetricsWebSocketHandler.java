package com.team.chat.metrics;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * Streams live JSON metrics snapshots to /metrics dashboard clients connected on /ws-metrics.
 */
@Component
public class MetricsWebSocketHandler extends TextWebSocketHandler {

    private final MetricsService metricsService;

    public MetricsWebSocketHandler(MetricsService metricsService) {
        this.metricsService = metricsService;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        metricsService.addSubscriber(session);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        metricsService.removeSubscriber(session);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        metricsService.removeSubscriber(session);
    }
}
