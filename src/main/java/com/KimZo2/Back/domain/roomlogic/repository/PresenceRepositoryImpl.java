package com.KimZo2.Back.domain.roomlogic.repository;

import com.KimZo2.Back.global.util.KeyFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import org.springframework.data.redis.core.script.DefaultRedisScript;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class PresenceRepositoryImpl implements PresenceRepository {
    private final StringRedisTemplate redisTemplate;

    private final DefaultRedisScript<Long> pingLua;

    @Override
    public void updateSession(UUID roomId, UUID userId, String sessionId,
                              int presenceTtlSec, int userRoomTtlSec, long nowMs) {
        redisTemplate.execute(pingLua, List.of(KeyFactory.roomMeta(roomId),
                        KeyFactory.presence(roomId, userId, sessionId), KeyFactory.roomSeen(roomId),
                        KeyFactory.userRoom(userId)), roomId.toString(), userId.toString(), sessionId,
                String.valueOf(presenceTtlSec), String.valueOf(userRoomTtlSec), String.valueOf(nowMs));
    }
}
