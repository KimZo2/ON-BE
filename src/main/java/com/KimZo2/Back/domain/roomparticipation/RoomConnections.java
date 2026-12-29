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
    public record Binding(UUID roomId, RoomPrincipal user, boolean leaving) {}

    private final Map<String, Binding> joined = new ConcurrentHashMap<>();
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> authorizedLua;

    public boolean joined(String sessionId) {
        Binding binding = joined.get(sessionId);
        return binding != null && authorized(sessionId, binding.roomId());
    }

    public boolean bound(String sessionId, UUID roomId, UUID userId) {
        Binding binding = joined.get(sessionId);
        return binding != null && binding.roomId().equals(roomId) && binding.user().id().equals(userId);
    }

    public boolean authorized(String sessionId, UUID roomId) {
        return authorized(sessionId, roomId, false);
    }

    public boolean authorized(String sessionId, UUID roomId, boolean expirationNotice) {
        Binding binding = joined.get(sessionId);
        if (binding == null || !binding.roomId().equals(roomId) || binding.leaving() || binding.user().expired()) return false;
        // Redis has already expired the metadata by the time the final notice is published.
        if (expirationNotice) return true;
        return Long.valueOf(1).equals(redis.execute(authorizedLua, List.of(KeyFactory.roomMeta(roomId)),
                roomId.toString(), binding.user().getName(), sessionId));
    }

    public void bind(String sessionId, UUID roomId, RoomPrincipal user) {
        joined.put(sessionId, new Binding(roomId, user, false));
    }

    // The transport close event can run before the controller receives an explicit LEAVE.
    public void markLeaving(String sessionId, UUID roomId) {
        joined.computeIfPresent(sessionId, (key, binding) -> binding.roomId().equals(roomId)
                ? new Binding(roomId, binding.user(), true) : binding);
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
