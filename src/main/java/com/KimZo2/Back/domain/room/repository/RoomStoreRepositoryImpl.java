package com.KimZo2.Back.domain.room.repository;

import com.KimZo2.Back.global.entity.Room;
import com.KimZo2.Back.global.exception.CustomException;
import com.KimZo2.Back.global.exception.ErrorCode;
import com.KimZo2.Back.global.util.KeyFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class RoomStoreRepositoryImpl implements RoomStoreRepository {
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> createRoomLua;

    // Only the failed attempt can release its reservation. No other room shares these UUID keys.
    private static final DefaultRedisScript<Long> DISCARD = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then redis.call('DEL', KEYS[1]) end
            redis.call('DEL', KEYS[2], KEYS[6], KEYS[7], KEYS[8], KEYS[9], KEYS[10], KEYS[11])
            redis.call('DEL', KEYS[2] .. ':grace', KEYS[2] .. ':moveBudget')
            redis.call('SREM', KEYS[3], ARGV[1])
            redis.call('ZREM', KEYS[4], ARGV[1])
            redis.call('ZREM', KEYS[5], ARGV[1])
            return 1
            """, Long.class);

    private String nameKey(Room room) {
        return KeyFactory.roomName(room.getName().trim().toLowerCase(Locale.ROOT));
    }

    @Override
    public void reserveName(Room room) {
        if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(nameKey(room), room.getId().toString(),
                Duration.ofSeconds(60)))) {
            throw new CustomException(ErrorCode.DUPLICATE_ROOM_NAME);
        }
    }

    @Override
    public void publish(Room room) {
        UUID id = room.getId();
        // A zero roomTime is reserved for the persistent local study room.
        long ttl = Duration.ofHours(room.getRoomTime()).toSeconds();
        Long result = redis.execute(createRoomLua, List.of(nameKey(room), KeyFactory.roomMeta(id),
                        KeyFactory.roomActive(), KeyFactory.roomHot(), KeyFactory.roomPublic(), KeyFactory.roomNotify(id)),
                id.toString(), room.getName(), room.isPrivate() ? "1" : "0", room.getCreator().getId().toString(),
                String.valueOf(room.getMaxParticipants()), String.valueOf(room.getRoomType()), String.valueOf(ttl),
                String.valueOf(room.getCreatedAt().toInstant().toEpochMilli()));
        if (result == null || result != 1) throw new CustomException(ErrorCode.ROOM_CREATION_FAILED);
    }

    @Override
    public void discard(Room room) {
        UUID id = room.getId();
        redis.execute(DISCARD, List.of(nameKey(room), KeyFactory.roomMeta(id), KeyFactory.roomActive(),
                KeyFactory.roomHot(), KeyFactory.roomPublic(), KeyFactory.roomNotify(id),
                KeyFactory.roomMembers(id), KeyFactory.roomPos(id), KeyFactory.roomSeen(id),
                KeyFactory.roomNicknames(id), KeyFactory.roomSessions(id)), id.toString());
    }
}
