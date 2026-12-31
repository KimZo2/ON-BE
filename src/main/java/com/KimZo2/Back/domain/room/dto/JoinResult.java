package com.KimZo2.Back.domain.room.dto;

import java.util.List;
import java.util.UUID;

public record JoinResult(JoinStatus status, int count, String previousSession, UUID previousRoom,
                         RoomPosResponseDTO position, List<Departure> departures) {
    public record Departure(UUID roomId, String userId, long version) {}

    public JoinResult {
        if (departures == null) departures = List.of();
    }

    public JoinResult(JoinStatus status, int count) {
        this(status, count, null, null, null, List.of());
    }

    public enum JoinStatus { OK, ALREADY, FULL, INVALID_INVITE, CLOSED_OR_NOT_FOUND, ERROR }
}
