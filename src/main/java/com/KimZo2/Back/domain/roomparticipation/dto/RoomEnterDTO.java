package com.KimZo2.Back.domain.roomparticipation.dto;

import lombok.Getter;
import lombok.Setter;

@Getter @Setter
public class RoomEnterDTO {
    private String nickName;
    private String password;
    private String inviteToken;

    @Override
    public String toString() {
        return "RoomEnterDTO[nickName=" + nickName
                + ", password=" + (password == null ? "null" : "[REDACTED]")
                + ", inviteToken=" + (inviteToken == null ? "null" : "[REDACTED]") + "]";
    }
}
