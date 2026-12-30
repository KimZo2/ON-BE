package com.KimZo2.Back.domain.roomparticipation.repository;

import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;

import java.util.UUID;

public interface JoinRepository {
    default JoinResult join(UUID roomId, RoomPrincipal user, String sessionId, long now) {
        return join(roomId, user, sessionId, now, null);
    }
    JoinResult join(UUID roomId, RoomPrincipal user, String sessionId, long now, UUID previousHint);
    JoinResult leave(UUID roomId, RoomPrincipal user, String sessionId, long now);
    JoinResult disconnect(UUID roomId, RoomPrincipal user, String sessionId, long now);
    JoinResult sweep(UUID roomId, long now);
}
