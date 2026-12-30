package com.KimZo2.Back.domain.roomparticipation.service;

import com.KimZo2.Back.domain.guest.GuestRoom;
import com.KimZo2.Back.domain.study.StudyService;
import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.room.dto.JoinResult.JoinStatus;
import com.KimZo2.Back.domain.room.repository.RoomRepository;
import com.KimZo2.Back.domain.roomlogic.service.LogicService;
import com.KimZo2.Back.domain.roomparticipation.RoomConnections;
import com.KimZo2.Back.domain.roomparticipation.RoomConnections.Binding;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.roomparticipation.dto.RoomEnterResponseDTO;
import com.KimZo2.Back.domain.roomparticipation.repository.JoinRepository;
import com.KimZo2.Back.domain.roomparticipation.repository.RoomFunctionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import com.KimZo2.Back.global.config.SocketRegistry;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.time.Clock;
import java.util.UUID;

@Service
@Slf4j
@RequiredArgsConstructor
public class ParticipationService {
    private final Clock clock;
    private final StudyService studies;
    private final PasswordEncoder passwords;
    private final RoomRepository rooms;
    private final JoinRepository joins;
    private final RoomFunctionRepository runtime;
    private final LogicService logic;
    private final GuestRoom guestRoom;
    private final RoomConnections connections;
    private final SocketRegistry sockets;
    private final SimpMessagingTemplate messages;

    public RoomEnterResponseDTO joinRoom(UUID roomId, RoomPrincipal user, String sessionId, String password) {
        synchronized (studies) {
            return join(roomId, user, sessionId, password);
        }
    }

    private RoomEnterResponseDTO join(UUID roomId, RoomPrincipal user, String sessionId, String password) {
        JoinResult result;
        try {
            if (user.expired() || !allowed(roomId, user, password)) {
                result = new JoinResult(JoinStatus.CLOSED_OR_NOT_FOUND, 0);
            } else {
                result = joins.join(roomId, user, sessionId, clock.millis(), studies.roomOf(user.id()));
            }
        } catch (DataAccessException e) {
            log.warn("Room lookup failed for {}", roomId, e);
            result = new JoinResult(JoinStatus.ERROR, 0);
        }

        var response = new RoomEnterResponseDTO(roomId, result.status().name(), user.getName(),
                user.nickname(), user.avatar(), result.count());
        if (result.status() == JoinStatus.OK || result.status() == JoinStatus.ALREADY) {
            connections.bind(sessionId, roomId, user);
            if (user.guest()) studies.joined(roomId, user.id(), sessionId, result);
            String old = result.previousSession();
            if (old != null && !old.equals(sessionId) && connections.bound(old, result.previousRoom(), user.id())) {
                sockets.close(old, "Room opened in another connection");
            }
            // A transport disconnect may have finished while Redis was deciding the join.
            if (!sockets.isOpen(sessionId)) {
                disconnect(sessionId);
            } else if (!connections.authorized(sessionId, roomId)) {
                // A simultaneous second JOIN may have won before the first binding was installed.
                sockets.close(sessionId, "Room opened in another connection");
            } else {
                messages.convertAndSend("/topic/room/" + roomId + "/msg", response);
            }
        } else {
            studies.departed(result, false);
        }
        // A failed JOIN may still have expired other participants while checking capacity.
        logic.broadcast(roomId, result, "SESSION_EXPIRED");
        return response;
    }

    private boolean allowed(UUID roomId, RoomPrincipal user, String password) {
        if (user.guest()) return guestRoom.allows(roomId); // Lua also checks active and public atomically.
        if (guestRoom.ids().contains(roomId) || !runtime.roomExists(roomId)) return false;
        if (!runtime.roomIsPrivate(roomId)) return true;
        if (password == null || password.isBlank()) return false;
        return rooms.findById(roomId).filter(room -> room.isStatus() && room.isPrivate())
                .map(room -> passwords.matches(password, room.getPassword())).orElse(false);
    }

    public void leaveRoom(UUID roomId, String sessionId) {
        synchronized (studies) {
            Binding binding = connections.remove(sessionId, roomId);
            if (binding != null) release(binding, sessionId, true);
        }
    }

    @EventListener
    public void disconnected(SessionDisconnectEvent event) {
        disconnect(event.getSessionId());
    }

    private void disconnect(String sessionId) {
        synchronized (studies) {
            Binding binding = connections.remove(sessionId);
            if (binding != null) release(binding, sessionId, binding.leaving());
        }
    }

    private void release(Binding binding, String sessionId, boolean explicit) {
        UUID roomId = binding.roomId();
        long now = clock.millis();
        JoinResult change = explicit ? joins.leave(roomId, binding.user(), sessionId, now)
                : joins.disconnect(roomId, binding.user(), sessionId, now);
        if (binding.user().guest()) studies.disconnected(roomId, binding.user().id(), sessionId, change);
        logic.broadcast(roomId, change, explicit ? "SELF_LOGOUT" : "SESSION_EXPIRED");
    }
}
