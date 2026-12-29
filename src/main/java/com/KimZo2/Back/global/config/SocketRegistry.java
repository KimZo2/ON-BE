package com.KimZo2.Back.global.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.handler.WebSocketHandlerDecoratorFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
@Slf4j
public class SocketRegistry implements WebSocketHandlerDecoratorFactory {
    private final Map<String, WebSocketSession> sockets = new ConcurrentHashMap<>();
    private final Map<String, Instant> expiry = new ConcurrentHashMap<>();

    @Override
    public WebSocketHandler decorate(WebSocketHandler handler) {
        return new WebSocketHandlerDecorator(handler) {
            @Override
            public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                sockets.put(session.getId(), session);
                super.afterConnectionEstablished(session);
            }

            @Override
            public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
                sockets.remove(session.getId());
                expiry.remove(session.getId());
                super.afterConnectionClosed(session, status);
            }
        };
    }

    public boolean isOpen(String sessionId) {
        WebSocketSession session = sockets.get(sessionId);
        return session != null && session.isOpen();
    }

    public void authenticated(String sessionId, Instant expiresAt) {
        expiry.put(sessionId, expiresAt);
    }

    @Scheduled(fixedDelay = 1000)
    public void expireSessions() {
        Instant now = Instant.now();
        expiry.forEach((id, end) -> {
            if (!end.isAfter(now)) close(id, "Session expired");
        });
    }

    public void close(String sessionId, String reason) {
        WebSocketSession socket = sockets.get(sessionId);
        if (socket == null || !socket.isOpen()) return;
        try {
            socket.close(CloseStatus.POLICY_VIOLATION.withReason(reason));
        } catch (IOException e) {
            log.warn("Socket close failed", e);
        }
    }
}
