package com.KimZo2.Back.domain.room.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import lombok.Getter;
import lombok.Setter;

@Getter @Setter
public class RoomCreateDTO {
    private String name;
    private String creatorNickname;
    private int maxParticipants;
    @JsonAlias("isPrivate")
    private boolean isPrivate;
    private String password;
    private int roomTime;
    private int roomType;
}
