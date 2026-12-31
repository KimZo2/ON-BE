package com.KimZo2.Back.domain.roomparticipation.controller;

import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.roomparticipation.dto.RoomEnterDTO;
import com.KimZo2.Back.domain.roomparticipation.dto.RoomEnterResponseDTO;
import com.KimZo2.Back.domain.roomparticipation.service.ParticipationService;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.handler.annotation.*;
import org.springframework.messaging.simp.annotation.SendToUser;
import org.springframework.stereotype.Controller;

import java.util.UUID;

@Controller
@RequiredArgsConstructor
public class ParticipationController {
    private final ParticipationService participation;

    @MessageMapping("/room/{roomId}/join")
    @SendToUser(value = "/queue/join", broadcast = false)
    public RoomEnterResponseDTO joinRoom(@DestinationVariable UUID roomId, @Payload(required = false) RoomEnterDTO dto,
                                         RoomPrincipal user, @Header("simpSessionId") String sessionId) {
        return participation.joinRoom(roomId, user, sessionId,
                dto == null ? null : dto.getPassword(),
                dto == null ? null : dto.getInviteToken());
    }

    @MessageMapping("/room/{roomId}/leave")
    public void leaveRoom(@DestinationVariable UUID roomId, @Header("simpSessionId") String sessionId) {
        participation.leaveRoom(roomId, sessionId);
    }
}
