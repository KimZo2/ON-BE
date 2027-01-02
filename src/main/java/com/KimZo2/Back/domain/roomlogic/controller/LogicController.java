package com.KimZo2.Back.domain.roomlogic.controller;

import com.KimZo2.Back.domain.roomlogic.dto.MoveCommand;
import com.KimZo2.Back.domain.roomlogic.dto.LogicCode;
import com.KimZo2.Back.domain.study.StudyService;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.roomlogic.dto.PingRequest;
import com.KimZo2.Back.domain.roomlogic.dto.Snapshot;
import com.KimZo2.Back.domain.roomlogic.service.LogicService;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.annotation.SendToUser;
import com.KimZo2.Back.domain.roomlogic.dto.MoveAck;
import org.springframework.stereotype.Controller;

import java.security.Principal;
import java.time.Instant;
import java.util.UUID;

@Controller
@RequiredArgsConstructor
public class LogicController {
    private final LogicService logicService;
    private final StudyService studies;

    // 방 단위 Ping (Presence 유지)
    @MessageMapping("room/{roomId}/ping")
    public void userPing(@DestinationVariable UUID roomId, Principal principal,
                         @Header(name = "simpSessionId") String sessionId,
                         @Payload(required = false) PingRequest ping){
        UUID userId = UUID.fromString(principal.getName());
        long now = Instant.now().toEpochMilli();

        logicService.updateSession(roomId, userId, sessionId, now);
    }

    // 좌표 이동
    @MessageMapping("room/{roomId}/move")
    @SendToUser(value = "/queue/move-ack", broadcast = false)
    public MoveAck userCoordinate(@DestinationVariable UUID roomId, RoomPrincipal principal,
                     @Header(name = "simpSessionId") String sessionId,
                     @Payload MoveCommand cmd) {
        if (!principal.guest()) return logicService.updatePosition(roomId, principal, sessionId, cmd);
        synchronized (studies) {
            if (studies.seated(roomId, principal.id())) {
                return new MoveAck(roomId, false, LogicCode.SEATED, 0, System.currentTimeMillis(), 0,
                        cmd == null ? null : cmd.seq(), null, null);
            }
            studies.ensureSeatedSynced(roomId);
            return logicService.updatePosition(roomId, principal, sessionId, cmd);
        }
    }

    @MessageMapping("room/{roomId}/sync")
    @SendToUser(value = "/queue/pos-snapshot", broadcast = false)
    public Snapshot userSYNC(@DestinationVariable UUID roomId, RoomPrincipal principal,
                             @Header("simpSessionId") String sessionId) {
        return logicService.loadSnapshot(roomId, principal.id(), sessionId);
    }
}
