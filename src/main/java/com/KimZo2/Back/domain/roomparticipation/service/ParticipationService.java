package com.KimZo2.Back.domain.roomparticipation.service;

import com.KimZo2.Back.domain.friendroom.FriendRoomRepository.FriendRoomRecord;
import com.KimZo2.Back.domain.friendroom.FriendRoomService;
import com.KimZo2.Back.domain.friendroom.FriendRoomService.JoinAuthResult;
import com.KimZo2.Back.domain.guest.GuestRoom;
import com.KimZo2.Back.domain.study.SchoolDesks;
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
import com.KimZo2.Back.global.entity.Room;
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
import java.time.Instant;
import java.util.UUID;

@Service
@Slf4j
@RequiredArgsConstructor
public class ParticipationService {
    private static final String ROOM_KIND_PUBLIC_SCHOOL = "PUBLIC_SCHOOL";
    private static final String ROOM_KIND_LEGACY_MEMBER = "LEGACY_MEMBER";

    private final Clock clock;
    private final StudyService studies;
    private final PasswordEncoder passwords;
    private final RoomRepository rooms;
    private final JoinRepository joins;
    private final RoomFunctionRepository runtime;
    private final LogicService logic;
    private final GuestRoom guestRoom;
    private final FriendRoomService friendRooms;
    private final RoomConnections connections;
    private final SocketRegistry sockets;
    private final SimpMessagingTemplate messages;

    private record JoinMeta(String name, String roomKind, String layoutId, Integer maxParticipants, Instant meetingEndsAt) {}

    public RoomEnterResponseDTO joinRoom(UUID roomId, RoomPrincipal user, String sessionId, String password) {
        return joinRoom(roomId, user, sessionId, password, null);
    }

    public RoomEnterResponseDTO joinRoom(UUID roomId, RoomPrincipal user, String sessionId, String password, String inviteToken) {
        synchronized (studies) {
            return join(roomId, user, sessionId, password, inviteToken);
        }
    }

    private RoomEnterResponseDTO join(UUID roomId, RoomPrincipal user, String sessionId, String password, String inviteToken) {
        JoinResult result;
        JoinMeta meta = null;
        long now = clock.millis();
        String attemptId = null;
        UUID previousRoom = studies.roomOf(user.id());
        if (previousRoom == null) previousRoom = connections.roomOf(user.id());
        boolean joinStarted = false;
        try {
            connections.flushPendingAbort(user.id());
            connections.flushPendingAbortsForRoom(roomId);
            if (user.expired()) {
                result = new JoinResult(JoinStatus.CLOSED_OR_NOT_FOUND, 0);
            } else if (!sockets.isOpen(sessionId)) {
                return null;
            } else if (user.guest()) {
                if (guestRoom.allows(roomId)) {
                    meta = schoolMeta(roomId);
                    if (sockets.isOpen(sessionId)) {
                        attemptId = UUID.randomUUID().toString();
                        connections.beginJoin(user.id());
                        joinStarted = true;
                        result = joins.join(roomId, user, sessionId, now, previousRoom, false, attemptId);
                    } else {
                        result = new JoinResult(JoinStatus.ERROR, 0);
                    }
                } else {
                    JoinAuthResult auth = friendRooms.authorizeJoin(roomId, user, inviteToken, now);
                    result = switch (auth.decision()) {
                        case ALLOWED, ALLOWED_RETURNING -> {
                            FriendRoomRecord friendRoom = auth.room();
                            meta = new JoinMeta(friendRoom.name(), FriendRoomService.ROOM_KIND_FRIEND_SOLO,
                                    friendRoom.layoutId(), friendRoom.maxParticipants(), friendRoom.meetingEndsAt());
                            if (!sockets.isOpen(sessionId)) {
                                yield new JoinResult(JoinStatus.ERROR, 0);
                            }
                            boolean returningOnly = auth.decision() == JoinAuthResult.Decision.ALLOWED_RETURNING;
                            attemptId = UUID.randomUUID().toString();
                            connections.beginJoin(user.id());
                            joinStarted = true;
                            yield joins.join(roomId, user, sessionId, now, previousRoom, returningOnly, attemptId);
                        }
                        case INVALID_INVITE -> new JoinResult(JoinStatus.INVALID_INVITE, 0);
                        case NOT_FRIEND_ROOM, CLOSED_OR_NOT_FOUND -> new JoinResult(JoinStatus.CLOSED_OR_NOT_FOUND, 0);
                    };
                }
            } else if (!memberAllowed(roomId, password)) {
                result = new JoinResult(JoinStatus.CLOSED_OR_NOT_FOUND, 0);
            } else {
                meta = memberMeta(roomId);
                if (sockets.isOpen(sessionId)) {
                    attemptId = UUID.randomUUID().toString();
                    connections.beginJoin(user.id());
                    joinStarted = true;
                    result = joins.join(roomId, user, sessionId, now, previousRoom, false, attemptId);
                } else {
                    result = new JoinResult(JoinStatus.ERROR, 0);
                }
            }
        } catch (DataAccessException e) {
            if (attemptId != null) {
                connections.recordPendingAbort(user.id(), roomId, previousRoom, attemptId);
            }
            log.warn("Room lookup failed for {}", roomId, e);
            result = new JoinResult(JoinStatus.ERROR, 0);
        } finally {
            if (joinStarted) {
                connections.endJoin(user.id());
            }
        }

        boolean accepted = result.status() == JoinStatus.OK || result.status() == JoinStatus.ALREADY;
        var response = accepted && meta != null
                ? new RoomEnterResponseDTO(roomId, result.status().name(), user.getName(), user.nickname(),
                        user.avatar(), result.count(), meta.name(), meta.roomKind(), meta.layoutId(),
                        meta.maxParticipants(), meta.meetingEndsAt())
                : new RoomEnterResponseDTO(roomId, result.status().name(), user.getName(),
                        user.nickname(), user.avatar(), result.count());

        if (accepted) {
            connections.bind(sessionId, roomId, user);
            if (user.guest()) studies.joined(roomId, user.id(), sessionId, result);
            String old = result.previousSession();
            if (old != null && !old.equals(sessionId) && connections.bound(old, result.previousRoom(), user.id())) {
                sockets.close(old, "Room opened in another connection");
            }
            // A transport disconnect may have finished while Redis was deciding the join.
            if (!sockets.isOpen(sessionId)) {
                disconnect(sessionId);
            } else {
                boolean stillAuthorized = true;
                try {
                    stillAuthorized = connections.authorized(sessionId, roomId);
                } catch (DataAccessException e) {
                    log.warn("Post-join authorization check failed for room {}", roomId, e);
                }
                if (!stillAuthorized) {
                    // A simultaneous second JOIN may have won before the first binding was installed.
                    sockets.close(sessionId, "Room opened in another connection");
                } else {
                    messages.convertAndSend("/topic/room/" + roomId + "/msg", response);
                }
            }
        } else {
            studies.departed(result, false);
        }
        // A failed JOIN may still have expired other participants while checking capacity.
        logic.broadcast(roomId, result, "SESSION_EXPIRED");
        return !accepted && !sockets.isOpen(sessionId) ? null : response;
    }

    private boolean memberAllowed(UUID roomId, String password) {
        if (guestRoom.ids().contains(roomId) || friendRooms.findActive(roomId).isPresent() || !runtime.roomExists(roomId)) {
            return false;
        }
        if (!runtime.roomIsPrivate(roomId)) return true;
        if (password == null || password.isBlank()) return false;
        return rooms.findById(roomId).filter(room -> room.isStatus() && room.isPrivate())
                .map(room -> passwords.matches(password, room.getPassword())).orElse(false);
    }

    private JoinMeta schoolMeta(UUID roomId) {
        Room room = rooms.findById(roomId).orElse(null);
        return new JoinMeta(
                room == null ? null : room.getName(),
                ROOM_KIND_PUBLIC_SCHOOL,
                SchoolDesks.LAYOUT_ID,
                room == null ? 40 : room.getMaxParticipants(),
                null
        );
    }

    private JoinMeta memberMeta(UUID roomId) {
        Room room = rooms.findById(roomId).orElse(null);
        return new JoinMeta(
                room == null ? runtime.getRoomName(roomId) : room.getName(),
                ROOM_KIND_LEGACY_MEMBER,
                null,
                room == null ? null : room.getMaxParticipants(),
                null
        );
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
        connections.flushPendingAbort(binding.user().id());
        JoinResult change = explicit ? joins.leave(roomId, binding.user(), sessionId, now)
                : joins.disconnect(roomId, binding.user(), sessionId, now);
        if (binding.user().guest()) studies.disconnected(roomId, binding.user().id(), sessionId, change);
        logic.broadcast(roomId, change, explicit ? "SELF_LOGOUT" : "SESSION_EXPIRED");
    }
}
