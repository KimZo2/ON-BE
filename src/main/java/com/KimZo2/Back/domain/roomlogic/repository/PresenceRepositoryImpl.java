package com.KimZo2.Back.domain.roomlogic.repository;

import com.KimZo2.Back.global.util.KeyFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

import org.springframework.data.redis.core.script.DefaultRedisScript;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class PresenceRepositoryImpl implements PresenceRepository {
    private final StringRedisTemplate redisTemplate;

    private static final DefaultRedisScript<Long> PING = new DefaultRedisScript<>("""
            if redis.call('HGET', KEYS[1], ARGV[1]) ~= ARGV[2] then return 0 end
            redis.call('SET', KEYS[2], '1', 'EX', ARGV[3])
            redis.call('ZADD', KEYS[3], ARGV[5], ARGV[1])
            redis.call('SET', KEYS[4], ARGV[6], 'EX', ARGV[4])
            return 1
            """, Long.class);

    @Override
    public void updateSession(UUID roomId, UUID userId, String sessionId,
                              int presenceTtlSec, int userRoomTtlSec, long nowMs) {
        redisTemplate.execute(PING, List.of(KeyFactory.roomSessions(roomId),
                        KeyFactory.presence(roomId, userId, sessionId), KeyFactory.roomSeen(roomId),
                        KeyFactory.userRoom(userId)), userId.toString(), sessionId, String.valueOf(presenceTtlSec),
                String.valueOf(userRoomTtlSec), String.valueOf(nowMs), roomId.toString());
    }

    @Override
    public void deleteSession(UUID roomId, UUID userId, String sessionId) {
        redisTemplate.delete(KeyFactory.presence(roomId, userId, sessionId));
    }

    @Override
    public Set<String> findExpiredUserInRoom(String roomIdStr, int presenceTtlSec) {
        String seenKey = KeyFactory.roomSeen(UUID.fromString(roomIdStr));
        long expiredBefore = System.currentTimeMillis() - (presenceTtlSec * 1000L);
        Set<String> expiredUserIds = redisTemplate.opsForZSet().rangeByScore(seenKey, 0, expiredBefore);
        return expiredUserIds != null ? expiredUserIds : Set.of();
    }
}
