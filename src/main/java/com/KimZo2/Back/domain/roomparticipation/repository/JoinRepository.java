package com.KimZo2.Back.domain.roomparticipation.repository;

import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;

import java.util.UUID;

public interface JoinRepository {
    JoinResult join(UUID roomId, RoomPrincipal user, String sessionId, long now);
    JoinResult leave(UUID roomId, RoomPrincipal user, String sessionId, long now);
    JoinResult disconnect(UUID roomId, RoomPrincipal user, String sessionId, long now);
    JoinResult sweep(UUID roomId, long now);
}
