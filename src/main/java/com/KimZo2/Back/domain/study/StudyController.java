package com.KimZo2.Back.domain.study;

import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.study.StudyProtocol.Command;
import com.KimZo2.Back.domain.study.StudyProtocol.Reply;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.simp.annotation.SendToUser;
import org.springframework.stereotype.Controller;

import java.util.UUID;

@Controller
@RequiredArgsConstructor
public class StudyController {
    private final StudyService studies;

    @MessageMapping("room/{roomId}/study")
    @SendToUser(value = "/queue/study", broadcast = false)
    public Reply command(@DestinationVariable UUID roomId, RoomPrincipal user,
                         @Header("simpSessionId") String session, Command command) {
        return studies.command(roomId, user, session, command);
    }
}
