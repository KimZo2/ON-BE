package com.KimZo2.Back.domain.roomparticipation.repository;

import com.KimZo2.Back.global.util.KeyFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class RoomCleanUpRepositoryImpl implements RoomCleanUpRepository {

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> deleteRoomLua; // 스크립트 주입


    @Override
    public void deleteAllRoomData(UUID roomId) {

        List<String> keys = List.of(
                KeyFactory.roomMeta(roomId),       // KEYS[1]
                KeyFactory.roomMembers(roomId),    // KEYS[2]
                KeyFactory.roomPos(roomId),        // KEYS[3]
                KeyFactory.roomSeen(roomId),       // KEYS[4]
                KeyFactory.roomActive(),           // KEYS[5]
                KeyFactory.roomHot(),              // KEYS[6]
                KeyFactory.roomPublic(),           // KEYS[7]
                KeyFactory.roomNicknames(roomId),  // KEYS[8]
                KeyFactory.roomNotify(roomId),     // KEYS[9]
                KeyFactory.roomSessions(roomId)
        );

        redisTemplate.execute(deleteRoomLua, keys, roomId.toString());
    }
}
