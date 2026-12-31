package com.KimZo2.Back.domain.roomparticipation.repository;

import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Repository
@RequiredArgsConstructor
class JoinRepositoryImpl implements JoinRepository {
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<String> membershipLua;
    private final ObjectMapper mapper;
    @Value("${app.room.session.presence-ttl-seconds:120}") private int liveTtl;
    @Value("${app.room.session.userroom-ttl-seconds:360}") private int roomTtl;
    @Value("${app.room.join-deadline-ms:2000}") private long joinDeadlineMs;
    @Value("${app.redis.command-timeout-ms:2500}") private long commandTimeoutMs;

    @PostConstruct
    void validateTimeouts() {
        if (joinDeadlineMs <= 0 || joinDeadlineMs >= commandTimeoutMs) {
            throw new IllegalStateException(
                    "app.room.join-deadline-ms (" + joinDeadlineMs
                            + ") must be > 0 and < app.redis.command-timeout-ms (" + commandTimeoutMs + ")");
        }
    }

    @Override
    public JoinResult join(UUID roomId, RoomPrincipal user, String sessionId, long now,
                           UUID previousHint, boolean returningOnly, String attemptId) {
        return apply("JOIN", roomId, user == null ? "" : user.getName(), user, sessionId, now,
                previousHint, returningOnly, attemptId == null ? "" : attemptId);
    }

    @Override
    public JoinResult abortJoin(UUID roomId, UUID userId, String attemptId, long now) {
        return apply("ABORT", roomId, userId == null ? "" : userId.toString(), null, "", now,
                null, false, attemptId == null ? "" : attemptId);
    }

    @Override
    public JoinResult disconnect(UUID roomId, RoomPrincipal user, String sessionId, long now) {
        return apply("DISCONNECT", roomId, user == null ? "" : user.getName(), user, sessionId, now, null, false, "");
    }

    @Override
    public JoinResult leave(UUID roomId, RoomPrincipal user, String sessionId, long now) {
        return apply("LEAVE", roomId, user == null ? "" : user.getName(), user, sessionId, now, null, false, "");
    }

    @Override
    public JoinResult sweep(UUID roomId, long now) {
        return apply("SWEEP", roomId, "", null, "", now, null, false, "");
    }

    private long resolveJoinDeadline() {
        if (joinDeadlineMs <= 0) return 0L;
        Long redisNow = redis.execute((RedisCallback<Long>) conn -> conn.serverCommands().time(TimeUnit.MILLISECONDS));
        return redisNow == null ? 0L : redisNow + joinDeadlineMs;
    }

    private JoinResult apply(String operation, UUID roomId, String userId, RoomPrincipal user, String sessionId,
                             long now, UUID previousHint, boolean returningOnly, String attemptId) {
        String deadline = "JOIN".equals(operation) ? Long.toString(resolveJoinDeadline()) : "0";
        String response = redis.execute(membershipLua, List.of(KeyFactory.roomMeta(roomId)),
                operation, roomId.toString(), userId, sessionId,
                Long.toString(now), Integer.toString(liveTtl),
                user == null ? "" : Long.toString(user.expiresAt().toEpochMilli()),
                Boolean.toString(user != null && user.guest()), user == null ? "" : user.nickname(),
                Integer.toString(roomTtl), user == null ? "" : Integer.toString(user.avatar()),
                previousHint == null ? "" : previousHint.toString(),
                Boolean.toString(returningOnly), deadline, attemptId);
        try {
            return mapper.readValue(response, JoinResult.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid room transition", e);
        }
    }
}
