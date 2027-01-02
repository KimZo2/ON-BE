package com.KimZo2.Back.domain.roomlogic.service;

import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.room.dto.RoomPosResponseDTO;
import com.KimZo2.Back.domain.roomlogic.dto.*;
import com.KimZo2.Back.domain.roomlogic.repository.PositionRepository;
import com.KimZo2.Back.domain.roomlogic.repository.PresenceRepository;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.study.RoomLayout;
import com.KimZo2.Back.domain.study.RoomLayouts;
import com.KimZo2.Back.global.util.KeyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class LogicService {
    private final PresenceRepository presence;
    private final PositionRepository positions;
    private final SimpMessagingTemplate messages;
    private final StringRedisTemplate redis;
    private final RoomLayouts layouts;
    @Value("${app.room.session.presence-ttl-seconds:120}") private int presenceTtl;
    @Value("${app.room.session.userroom-ttl-seconds:360}") private int roomTtl;

    @Autowired
    public LogicService(PresenceRepository presence, PositionRepository positions, SimpMessagingTemplate messages,
                        StringRedisTemplate redis, RoomLayouts layouts) {
        this.presence = presence;
        this.positions = positions;
        this.messages = messages;
        this.redis = redis;
        this.layouts = layouts;
    }

    public LogicService(PresenceRepository presence, PositionRepository positions, SimpMessagingTemplate messages) {
        this(presence, positions, messages, null, new RoomLayouts(Map.of()));
    }

    // Keep versions only. A late flush must never replay coordinates from a prior connection.
    private final Map<UUID, Map<UUID, Long>> pending = new ConcurrentHashMap<>();

    public void updateSession(UUID roomId, UUID userId, String sessionId, long now) {
        presence.updateSession(roomId, userId, sessionId, presenceTtl, roomTtl, now);
    }

    public MoveAck updatePosition(UUID roomId, RoomPrincipal user, String sessionId, MoveCommand cmd) {
        long now = System.currentTimeMillis();
        Long requestedSeq = cmd == null ? null : cmd.seq();
        if (!inBounds(roomId, user.guest(), cmd)) {
            return new MoveAck(roomId, false, LogicCode.OUT_OF_BOUNDS, 0, now, 0, requestedSeq, null, null);
        }
        var result = positions.move(roomId, user, sessionId, cmd, now);
        if (result.status() == LogicCode.COLLISION) {
            var pos = result.position();
            return new MoveAck(roomId, false, LogicCode.COLLISION, result.seq(), now,
                    pos == null ? 0 : pos.version(), requestedSeq,
                    pos == null ? null : pos.x(), pos == null ? null : pos.y());
        }
        if (result.status() != LogicCode.OK) {
            return new MoveAck(roomId, false, result.status(), result.seq(), now, 0, requestedSeq, null, null);
        }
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
        return new MoveAck(roomId, true, LogicCode.OK, pos.seq(), now, pos.version(), requestedSeq, null, null);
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

    private boolean inBounds(UUID roomId, boolean guest, MoveCommand cmd) {
        if (!guest) return cmd.valid(false);
        Object raw = redis == null || redis.opsForHash() == null ? null
                : redis.opsForHash().get(KeyFactory.roomMeta(roomId), "layoutId");
        RoomLayout layout = layouts.find(raw == null ? null : raw.toString()).orElseGet(layouts::schoolPublic);
        return cmd.valid(layout.width(), layout.height());
    }

    private void publish(UUID roomId, Map<UUID, Long> versions) {
        var updates = positions.current(roomId, versions);
        if (!updates.isEmpty()) {
            messages.convertAndSend("/topic/room/" + roomId + "/pos",
                    Map.of("roomId", roomId, "updates", updates, "serverTs", System.currentTimeMillis()));
        }
    }
}
