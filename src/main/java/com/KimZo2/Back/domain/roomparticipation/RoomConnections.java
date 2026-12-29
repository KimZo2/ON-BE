package com.KimZo2.Back.domain.roomparticipation;

import com.KimZo2.Back.global.util.KeyFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
@RequiredArgsConstructor
public class RoomConnections {
    public record Binding(UUID roomId, RoomPrincipal user) {}

    private final Map<String, Binding> joined = new ConcurrentHashMap<>();
    private final StringRedisTemplate redis;
    private static final DefaultRedisScript<Long> AUTHORIZED = new DefaultRedisScript<>("""
            if redis.call('HGET', KEYS[1], 'active') == 'true'
                and redis.call('HGET', KEYS[2], ARGV[1]) == ARGV[2] then return 1 end
            return 0
            """, Long.class);

    public boolean bound(String sessionId, UUID roomId, UUID userId) {
        Binding binding = joined.get(sessionId);
        return binding != null && binding.roomId().equals(roomId) && binding.user().id().equals(userId);
    }

    public boolean authorized(String sessionId, UUID roomId) {
        return authorized(sessionId, roomId, false);
    }

    public boolean authorized(String sessionId, UUID roomId, boolean expirationNotice) {
        Binding binding = joined.get(sessionId);
        if (binding == null || !binding.roomId().equals(roomId) || binding.user().expired()) return false;
        // Redis has already expired the metadata by the time the final notice is published.
        if (expirationNotice) return true;
        return Long.valueOf(1).equals(redis.execute(AUTHORIZED,
                List.of(KeyFactory.roomMeta(roomId), KeyFactory.roomSessions(roomId)),
                binding.user().getName(), sessionId));
    }

    public Binding bind(String sessionId, UUID roomId, RoomPrincipal user) {
        return joined.put(sessionId, new Binding(roomId, user));
    }

    public Binding remove(String sessionId, UUID roomId) {
        Binding binding = joined.get(sessionId);
        if (binding == null || !binding.roomId().equals(roomId)) return null;
        return joined.remove(sessionId, binding) ? binding : null;
    }

    public Binding remove(String sessionId) {
        return joined.remove(sessionId);
    }
}
