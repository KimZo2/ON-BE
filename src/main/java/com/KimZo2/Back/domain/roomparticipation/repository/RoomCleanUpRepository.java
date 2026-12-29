package com.KimZo2.Back.domain.roomparticipation.repository;

import java.util.UUID;

public interface RoomCleanUpRepository {
    Long removeUser(UUID roomId, String userId, String sessionId, long expiredBefore);
    void deleteAllRoomData(UUID roomId);
}
