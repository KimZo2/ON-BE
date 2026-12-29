package com.KimZo2.Back.domain.roomlogic.repository;

import com.KimZo2.Back.domain.room.dto.RoomPosResponseDTO;
import com.KimZo2.Back.domain.roomlogic.dto.LogicCode;
import com.KimZo2.Back.domain.roomlogic.dto.MoveCommand;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;

import java.util.*;

public interface PositionRepository {
    record MoveResult(LogicCode status, long seq, RoomPosResponseDTO position, boolean jumpChanged) {}

    MoveResult move(UUID roomId, RoomPrincipal user, String sessionId, MoveCommand cmd, long now);
    List<RoomPosResponseDTO> snapshot(UUID roomId, UUID userId, String sessionId);
    List<RoomPosResponseDTO> current(UUID roomId, Map<UUID, Long> versions);
}
