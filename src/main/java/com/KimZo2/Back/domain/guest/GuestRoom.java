package com.KimZo2.Back.domain.guest;

import com.KimZo2.Back.domain.room.dto.RoomListItemResponse;
import com.KimZo2.Back.domain.room.dto.RoomPageResponse;
import com.KimZo2.Back.domain.room.repository.RoomRepository;
import com.KimZo2.Back.domain.room.repository.RoomStoreRepository;
import com.KimZo2.Back.global.entity.Room;
import com.KimZo2.Back.global.util.KeyFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Component
@Transactional(readOnly = true)
public class GuestRoom implements ApplicationRunner {
    private final List<UUID> ids;
    private final RoomRepository rooms;
    private final RoomStoreRepository store;
    private final StringRedisTemplate redis;

    public GuestRoom(@Value("${app.guest.room-ids:${app.guest.room-id:}}") List<UUID> ids,
                     RoomRepository rooms, RoomStoreRepository store, StringRedisTemplate redis) {
        this.ids = List.copyOf(ids);
        this.rooms = rooms;
        this.store = store;
        this.redis = redis;
    }

    public List<UUID> ids() {
        return ids;
    }

    private boolean designated(Room room) {
        return !room.isPrivate() && room.isStatus() && room.getRoomTime() == 0;
    }

    public boolean allows(UUID roomId) {
        if (!ids.contains(roomId)) return false;
        return rooms.findById(roomId).filter(this::designated).map(room -> {
            ensureRuntime(room);
            return true;
        }).orElse(false);
    }

    private void ensureRuntime(Room room) {
        // PostgreSQL owns the configuration. A missing Redis runtime gets no synthetic users.
        String cap = (String) redis.opsForHash().get(KeyFactory.roomMeta(room.getId()), "roomMaximumPersonCnt");
        if (!String.valueOf(room.getMaxParticipants()).equals(cap)) store.publish(room);
    }

    public RoomPageResponse list(UUID userId, int page, int size) {
        String current = redis.opsForValue().get(KeyFactory.userRoom(userId));
        boolean returning = current != null && Boolean.TRUE.equals(redis.opsForSet()
                .isMember(KeyFactory.roomMembers(UUID.fromString(current)), userId.toString()));
        List<RoomListItemResponse> items = new ArrayList<>();
        for (Room room : rooms.findAllById(ids)) {
            if (!designated(room)) continue;
            ensureRuntime(room);
            UUID id = room.getId();
            var meta = redis.opsForHash().entries(KeyFactory.roomMeta(id));
            if (!"true".equals(meta.get("active")) || !"0".equals(meta.get("visibility"))) continue;
            int count = Math.toIntExact(redis.opsForSet().size(KeyFactory.roomMembers(id)));
            items.add(new RoomListItemResponse(id.toString(), room.getName(), count,
                    room.getMaxParticipants(), (int) room.getRoomType()));
        }
        // Keep a returning user in their room even when it is full. Stable ties follow the configured order.
        items.sort(Comparator.comparingInt((RoomListItemResponse item) -> {
            if (returning && item.roomId().equals(current)) return 0;
            if (item.roomCurrentPersonCnt() >= item.roomMaximumPersonCnt()) return 3;
            return item.roomCurrentPersonCnt() > 0 ? 1 : 2;
        }).thenComparing(Comparator.comparingInt(RoomListItemResponse::roomCurrentPersonCnt).reversed())
                .thenComparingInt(item -> ids.indexOf(UUID.fromString(item.roomId()))));
        int start = (int) Math.min((long) (page - 1) * size, items.size());
        int end = Math.min(start + size, items.size());
        return new RoomPageResponse(page, size, items.size(), end < items.size(), items.subList(start, end));
    }

    @Override
    public void run(ApplicationArguments args) {
        rooms.findAllById(ids).stream().filter(this::designated).forEach(store::publish);
    }
}
