package com.KimZo2.Back.domain.roomparticipation.repository;

import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
class JoinRepositoryImpl implements JoinRepository {
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<String> membershipLua;
    private final ObjectMapper mapper;
    @Value("${app.room.session.presence-ttl-seconds:120}") private int liveTtl;
    @Value("${app.room.session.userroom-ttl-seconds:360}") private int roomTtl;

    @Override
    public JoinResult join(UUID roomId, RoomPrincipal user, String sessionId, long now, UUID previousHint) {
        return apply("JOIN", roomId, user, sessionId, now, previousHint);
    }

    @Override
    public JoinResult disconnect(UUID roomId, RoomPrincipal user, String sessionId, long now) {
        return apply("DISCONNECT", roomId, user, sessionId, now, null);
    }

    @Override
    public JoinResult leave(UUID roomId, RoomPrincipal user, String sessionId, long now) {
        return apply("LEAVE", roomId, user, sessionId, now, null);
    }

    @Override
    public JoinResult sweep(UUID roomId, long now) {
        return apply("SWEEP", roomId, null, "", now, null);
    }

    private JoinResult apply(String operation, UUID roomId, RoomPrincipal user, String sessionId, long now, UUID previousHint) {
        String response = redis.execute(membershipLua, List.of(KeyFactory.roomMeta(roomId)),
                operation, roomId.toString(), user == null ? "" : user.getName(), sessionId,
                Long.toString(now), Integer.toString(liveTtl),
                user == null ? "" : Long.toString(user.expiresAt().toEpochMilli()),
                Boolean.toString(user != null && user.guest()), user == null ? "" : user.nickname(),
                Integer.toString(roomTtl), user == null ? "" : Integer.toString(user.avatar()),
                previousHint == null ? "" : previousHint.toString());
        try {
            return mapper.readValue(response, JoinResult.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid room transition", e);
        }
    }
}
