package com.KimZo2.Back.domain.roomparticipation.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Getter
@NoArgsConstructor
@AllArgsConstructor
public class RoomEnterResponseDTO {
    private UUID roomId;
    private String message;
    private String userId;
    private String nickName;
    private int avatar;
    private int count;
    private String name;
    private String roomKind;
    private String layoutId;
    private Integer maxParticipants;
    private Instant meetingEndsAt;
    private Instant serverNow;
    private UUID meetingId;
    private String meetingState;
    private Instant retainUntil;
    private Integer durationHours;

    public RoomEnterResponseDTO(UUID roomId, String message, String userId, String nickName, int avatar, int count) {
        this(roomId, message, userId, nickName, avatar, count, null, null, null, null, null, null, null, null, null, null);
    }

    public RoomEnterResponseDTO(UUID roomId, String message, String userId, String nickName, int avatar, int count,
                                String name, String roomKind, String layoutId, Integer maxParticipants, Instant meetingEndsAt) {
        this(roomId, message, userId, nickName, avatar, count, name, roomKind, layoutId, maxParticipants,
                meetingEndsAt, null, null, null, null, null);
    }
}
