package com.KimZo2.Back.domain.roomschedule;

import com.KimZo2.Back.domain.friendroom.FriendRoomService;
import com.KimZo2.Back.domain.guest.GuestRoom;
import com.KimZo2.Back.domain.study.StudyService;
import com.KimZo2.Back.domain.roomlogic.service.LogicService;
import com.KimZo2.Back.domain.roomparticipation.repository.JoinRepository;
import com.KimZo2.Back.domain.roomparticipation.repository.RoomCleanUpRepository;
import com.KimZo2.Back.domain.roomparticipation.repository.RoomFunctionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class ScheduleService {

    private final RoomFunctionRepository roomFunctionRepository;
    private final GuestRoom schools;
    private final FriendRoomService friendRooms;
    private final StudyService studies;
    private final JoinRepository joins;
    private final LogicService logic;
    private final RoomCleanUpRepository roomCleanUpRepository;

    @Scheduled(fixedDelay = 1000)
    public void cleanupExpiredUsers() {
        friendRooms.processLifecycle();
        var ids = new HashSet<>(roomFunctionRepository.allRoomIds());
        // Permanent schools must also be swept after a partial loss of the active room index.
        schools.ids().forEach(id -> ids.add(id.toString()));
        for (String id : ids) {
            try {
                UUID roomId = UUID.fromString(id);
                synchronized (studies) {
                    var result = joins.sweep(roomId, System.currentTimeMillis());
                    studies.departed(result, false);
                    logic.broadcast(roomId, result, "SESSION_EXPIRED");
                }
            } catch (RuntimeException e) {
                log.warn("Could not expire participants in room {}", id, e);
            }
        }
    }

    // 방 더미 데이터 정리
    @Scheduled(fixedDelay = 600000)
    public void cleanupRoomDummyData() {
        log.info("Starting orphaned room data cleanup task.");
        Set<String> allRoomIds = roomFunctionRepository.allRoomIds();
        if (allRoomIds == null || allRoomIds.isEmpty()) {
            log.info("No rooms found to clean up.");
            return;
        }

        int cleanupCount = 0;
        for (String roomIdStr : allRoomIds) {
            try {
                UUID roomId = UUID.fromString(roomIdStr);

                if (schools.ids().contains(roomId)) continue;
                boolean exists = roomFunctionRepository.roomExists(roomId);

                String roomName = roomFunctionRepository.getRoomName(roomId);

                // Check if the main room meta key exists
                if (!exists || roomName == null) {
                    log.info("Found orphaned room data for roomId: {}. Cleaning up.", roomId);
                    roomCleanUpRepository.deleteAllRoomData(roomId);
                    cleanupCount++;
                }
            } catch (IllegalArgumentException e) {
                log.warn("Invalid UUID format found in room list: {}", roomIdStr);
            } catch (Exception e) {
                log.error("Error during cleanup for room ID {}: {}", roomIdStr, e.getMessage());
            }
        }
        log.info("Finished orphaned room data cleanup task. Cleaned up {} orphaned room(s).", cleanupCount);
    }

}
