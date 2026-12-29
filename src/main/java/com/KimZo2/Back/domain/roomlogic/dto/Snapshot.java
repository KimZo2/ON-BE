package com.KimZo2.Back.domain.roomlogic.dto;

import com.KimZo2.Back.domain.room.dto.RoomPosResponseDTO;
import java.util.List;
import java.util.UUID;

public record Snapshot(UUID roomId, List<RoomPosResponseDTO> positions, long serverTs) {}
