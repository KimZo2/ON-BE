package com.KimZo2.Back.domain.roomlogic.service;

import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.room.dto.RoomPosResponseDTO;
import com.KimZo2.Back.domain.roomlogic.dto.*;
import com.KimZo2.Back.domain.roomlogic.repository.PositionRepository;
import com.KimZo2.Back.domain.roomlogic.repository.PresenceRepository;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class LogicService {
    private final PresenceRepository presence;
    private final PositionRepository positions;
    private final SimpMessagingTemplate messages;
    @Value("${app.room.session.presence-ttl-seconds:120}") private int presenceTtl;
    @Value("${app.room.session.userroom-ttl-seconds:360}") private int roomTtl;

    // Keep versions only. A late flush must never replay coordinates from a prior connection.
    private final Map<UUID, Map<UUID, Long>> pending = new ConcurrentHashMap<>();

    public void updateSession(UUID roomId, UUID userId, String sessionId, long now) {
        presence.updateSession(roomId, userId, sessionId, presenceTtl, roomTtl, now);
    }

    public MoveAck updatePosition(UUID roomId, RoomPrincipal user, String sessionId, MoveCommand cmd) {
        long now = System.currentTimeMillis();
        if (!cmd.valid(user.guest())) return new MoveAck(roomId, false, LogicCode.OUT_OF_BOUNDS, 0, now, 0);
        var result = positions.move(roomId, user, sessionId, cmd, now);
        if (result.status() != LogicCode.OK) return new MoveAck(roomId, false, result.status(), result.seq(), now, 0);
        var pos = result.position();
        // Both takeoff and landing must be visible even when two jumps occur within one batch.
        if (!pos.isMoving() || result.jumpChanged()) {
            publish(roomId, Map.of(user.id(), pos.version()));
        } else {
            pending.compute(roomId, (id, changes) -> {
                if (changes == null) changes = new HashMap<>();
                changes.merge(user.id(), pos.version(), Math::max);
                return changes;
            });
        }
        return new MoveAck(roomId, true, LogicCode.OK, pos.seq(), now, pos.version());
    }

    public Snapshot loadSnapshot(UUID roomId, UUID userId, String sessionId) {
        var values = positions.snapshot(roomId, userId, sessionId);
        return values == null ? null : new Snapshot(roomId, values, System.currentTimeMillis());
    }

    public void broadcast(UUID roomId, JoinResult result, String reason) {
        for (var departure : result.departures()) {
            messages.convertAndSend("/topic/room/" + departure.roomId() + "/leave",
                    new UserLeaveDTO(departure.userId(), departure.roomId().equals(roomId) ? reason : "SELF_LOGOUT",
                            departure.version()));
        }
        RoomPosResponseDTO pos = result.position();
        if (pos != null) publish(roomId, Map.of(pos.userId(), pos.version()));
    }

    @Scheduled(fixedDelay = 50)
    public void flushBatches() {
        for (UUID id : pending.keySet()) {
            var changes = pending.remove(id);
            if (changes != null) publish(id, changes);
        }
    }

    private void publish(UUID roomId, Map<UUID, Long> versions) {
        var updates = positions.current(roomId, versions);
        if (!updates.isEmpty()) {
            messages.convertAndSend("/topic/room/" + roomId + "/pos",
                    Map.of("roomId", roomId, "updates", updates, "serverTs", System.currentTimeMillis()));
        }
    }
}
