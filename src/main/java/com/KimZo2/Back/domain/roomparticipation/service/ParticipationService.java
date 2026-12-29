package com.KimZo2.Back.domain.roomparticipation.service;

import com.KimZo2.Back.domain.guest.GuestRoom;
import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.room.dto.JoinResult.JoinStatus;
import com.KimZo2.Back.domain.room.repository.RoomRepository;
import com.KimZo2.Back.domain.roomlogic.dto.UserLeaveDTO;
import com.KimZo2.Back.domain.roomlogic.repository.PresenceRepository;
import com.KimZo2.Back.domain.roomparticipation.RoomConnections;
import com.KimZo2.Back.domain.roomparticipation.RoomConnections.Binding;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.roomparticipation.dto.RoomEnterResponseDTO;
import com.KimZo2.Back.domain.roomparticipation.repository.JoinRepository;
import com.KimZo2.Back.domain.roomparticipation.repository.RoomCleanUpRepository;
import com.KimZo2.Back.domain.roomparticipation.repository.RoomFunctionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import com.KimZo2.Back.global.config.SocketRegistry;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.util.UUID;

@Service
@Slf4j
@RequiredArgsConstructor
public class ParticipationService {
    private final PasswordEncoder passwords;
    private final RoomRepository rooms;
    private final JoinRepository joins;
    private final RoomCleanUpRepository cleanup;
    private final RoomFunctionRepository runtime;
    private final PresenceRepository presence;
    private final GuestRoom guestRoom;
    private final RoomConnections connections;
    private final SocketRegistry sockets;
    private final SimpMessagingTemplate messages;

    @Value("${app.room.session.presence-ttl-seconds:120}") private int presenceTtlSec;
    @Value("${app.room.session.userroom-ttl-seconds:360}") private int userRoomTtlSec;

    public RoomEnterResponseDTO joinRoom(UUID roomId, RoomPrincipal user, String sessionId, String password) {
        JoinResult result;
        try {
            if (user.expired() || !allowed(roomId, user, password)) {
                result = new JoinResult(JoinStatus.CLOSED_OR_NOT_FOUND, 0);
            } else {
                result = joins.join(roomId, user.id(), user.nickname(), sessionId,
                        presenceTtlSec, userRoomTtlSec, System.currentTimeMillis(), user.guest());
            }
        } catch (DataAccessException e) {
            log.warn("Room lookup failed for {}", roomId, e);
            result = new JoinResult(JoinStatus.ERROR, 0);
        }

        var response = new RoomEnterResponseDTO(roomId, result.status().name(), user.getName(),
                user.nickname(), user.avatar(), result.count());
        if (result.status() == JoinStatus.OK || result.status() == JoinStatus.ALREADY) {
            Binding previous = connections.bind(sessionId, roomId, user);
            if (previous != null && !previous.roomId().equals(roomId)) {
                release(previous, sessionId, "SELF_LOGOUT");
            }
            String old = result.previousSession();
            if (old != null && !old.equals(sessionId) && connections.bound(old, roomId, user.id())) {
                sockets.close(old, "Room opened in another connection");
            }
            // A transport disconnect may have finished while Redis was deciding the join.
            if (!sockets.isOpen(sessionId)) {
                leaveRoom(roomId, sessionId);
            } else {
                messages.convertAndSend("/topic/room/" + roomId + "/msg", response);
            }
        }
        return response;
    }

    private boolean allowed(UUID roomId, RoomPrincipal user, String password) {
        if (user.guest()) return guestRoom.allows(roomId); // Lua also checks active and public atomically.
        if (!runtime.roomExists(roomId)) return false;
        if (!runtime.roomIsPrivate(roomId)) return true;
        if (password == null || password.isBlank()) return false;
        return rooms.findById(roomId).filter(room -> room.isStatus() && room.isPrivate())
                .map(room -> passwords.matches(password, room.getPassword())).orElse(false);
    }

    public void leaveRoom(UUID roomId, String sessionId) {
        Binding binding = connections.remove(sessionId, roomId);
        if (binding != null) release(binding, sessionId, "SELF_LOGOUT");
    }

    @EventListener
    public void disconnected(SessionDisconnectEvent event) {
        String sessionId = event.getSessionId();
        Binding binding = connections.remove(sessionId);
        if (binding != null) release(binding, sessionId, "SESSION_EXPIRED");
    }

    private void release(Binding binding, String sessionId, String reason) {
        UUID roomId = binding.roomId();
        String userId = binding.user().getName();
        Long removed = cleanup.removeUser(roomId, userId, sessionId, 0);
        presence.deleteSession(roomId, binding.user().id(), sessionId);
        if (Long.valueOf(1).equals(removed)) {
            messages.convertAndSend("/topic/room/" + roomId + "/leave", new UserLeaveDTO(userId, reason));
        }
    }
}
