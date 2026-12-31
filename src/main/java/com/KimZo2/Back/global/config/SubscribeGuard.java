package com.KimZo2.Back.global.config;

import com.KimZo2.Back.domain.roomparticipation.RoomConnections;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
@Slf4j
@RequiredArgsConstructor
public class SubscribeGuard implements ChannelInterceptor {
    private final RoomConnections connections;
    private final SocketRegistry sockets;
    private static final Pattern ROOM = Pattern.compile(
            "^/(app|topic)/room/([0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12})/([a-z-]+)$");
    private static final Set<String> TOPICS = Set.of("msg", "leave", "expiration", "notification", "pos", "pos-snapshot", "chat", "study");
    private static final Set<String> GUEST_ACTIONS = Set.of("msg", "leave", "expiration", "notification", "ping", "pos", "sync", "move", "study");
    private static final Set<String> COMMANDS = Set.of("leave", "ping", "move", "sync", "chat", "study");

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        var frame = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (frame == null) return message;
        boolean subscribe = frame.getCommand() == StompCommand.SUBSCRIBE;
        if (!subscribe && frame.getCommand() != StompCommand.SEND) return message;
        String dest = frame.getDestination();
        if (dest == null || !(frame.getUser() instanceof RoomPrincipal user)) return null;
        if (subscribe && dest.equals("/user/queue/join")) return message;
        if (subscribe && (dest.equals("/user/queue/pos-snapshot") || dest.equals("/user/queue/move-ack"))) {
            try {
                return connections.joined(frame.getSessionId()) ? message : null;
            } catch (DataAccessException e) {
                log.warn("Redis unavailable during queue subscribe authorization", e);
                return null;
            }
        }

        if (subscribe && dest.equals("/user/queue/study")) {
            try {
                return user.guest() && connections.joined(frame.getSessionId()) ? message : null;
            } catch (DataAccessException e) {
                log.warn("Redis unavailable during study queue subscribe authorization", e);
                return null;
            }
        }
        var match = ROOM.matcher(dest);
        if (!match.matches() || !match.group(1).equals(subscribe ? "topic" : "app")) return null;
        String action = match.group(3);
        if (!subscribe && action.equals("join")) return message;
        if (!(subscribe ? TOPICS : COMMANDS).contains(action)) return null;
        if (user.guest() && !GUEST_ACTIONS.contains(action)) return null;
        if (action.equals("study") && !user.guest()) return null;
        String session = frame.getSessionId();
        UUID room = UUID.fromString(match.group(2));
        boolean authorized;
        try {
            authorized = connections.authorized(session, room);
        } catch (DataAccessException e) {
            log.warn("Redis unavailable during room authorization for {}", room, e);
            return null;
        }
        if (!authorized) {
            if (connections.bound(session, room, user.id())) sockets.close(session, "Room session lost");
            return null;
        }
        if (!subscribe && action.equals("leave")) connections.markLeaving(session, room);
        return message;
    }

    // A broker subscription can outlive a leave, a takeover or the underlying guest session.
    public ChannelInterceptor outbound() {
        return new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                var headers = message.getHeaders();
                if (SimpMessageHeaderAccessor.getMessageType(headers) != SimpMessageType.MESSAGE) return message;
                String dest = SimpMessageHeaderAccessor.getDestination(headers);
                if (dest == null || !dest.startsWith("/topic/")) return message;
                var match = ROOM.matcher(dest);
                if (!match.matches()) return null;
                try {
                    return connections.authorized(SimpMessageHeaderAccessor.getSessionId(headers),
                            UUID.fromString(match.group(2)), match.group(3).equals("expiration")) ? message : null;
                } catch (DataAccessException e) {
                    log.warn("Redis unavailable during outbound authorization for {}", dest, e);
                    return null;
                }
            }
        };
    }
}
