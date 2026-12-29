package com.KimZo2.Back.domain.room.dto;

import java.util.UUID;

public record RoomPosResponseDTO(UUID userId, String nickname, int avatar, double x, double y,
                                 String direction, long seq, boolean isMoving, boolean jumping, long version) {}
