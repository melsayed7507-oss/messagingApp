package com.team.chat;

import com.team.chat.metrics.MetricsWebSocketHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final ChatHandler chatHandler;
    private final MetricsWebSocketHandler metricsWebSocketHandler;

    public WebSocketConfig(ChatHandler chatHandler, MetricsWebSocketHandler metricsWebSocketHandler) {
        this.chatHandler = chatHandler;
        this.metricsWebSocketHandler = metricsWebSocketHandler;
    }

    // Registers Protocol 1 (/ws), Protocol 2 (/ws-bin), and the live metrics stream (/ws-metrics)
    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(chatHandler, "/ws", "/ws-bin").setAllowedOrigins("*");
        registry.addHandler(metricsWebSocketHandler, "/ws-metrics").setAllowedOrigins("*");
    }
}
