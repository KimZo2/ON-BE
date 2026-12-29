package com.KimZo2.Back.domain.guest;

import com.KimZo2.Back.domain.room.repository.RoomRepository;
import com.KimZo2.Back.domain.room.repository.RoomStoreRepository;
import lombok.Getter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Component
public class GuestRoom implements ApplicationRunner {
    @Getter private final UUID id;
    private final RoomRepository rooms;
    private final RoomStoreRepository store;

    public GuestRoom(@Value("${app.guest.room-id:}") UUID id, RoomRepository rooms, RoomStoreRepository store) {
        this.id = id;
        this.rooms = rooms;
        this.store = store;
    }

    public boolean allows(UUID roomId) {
        return id != null && id.equals(roomId);
    }

    @Override
    @Transactional(readOnly = true)
    public void run(ApplicationArguments args) {
        if (id == null) return;
        var room = rooms.findById(id).orElseThrow();
        if (room.isPrivate() || !room.isStatus() || room.getRoomTime() != 0) {
            throw new IllegalStateException("Guest study room must be public, active and permanent");
        }
        store.publish(room);
    }
}
