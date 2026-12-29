package com.KimZo2.Back.domain.roomparticipation.repository;

import java.util.UUID;

public interface RoomCleanUpRepository {
    void deleteAllRoomData(UUID roomId);
}
