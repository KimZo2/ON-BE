package com.KimZo2.Back.domain.room.repository;

import com.KimZo2.Back.global.entity.Room;

public interface RoomStoreRepository {
    void reserveName(Room room);
    void publish(Room room);
    void discard(Room room);
}
