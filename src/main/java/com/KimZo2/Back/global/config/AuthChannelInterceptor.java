package com.KimZo2.Back.global.config;

import com.KimZo2.Back.domain.member.repository.MemberRepository;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import io.jsonwebtoken.JwtException;
import com.KimZo2.Back.global.jwt.JwtUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
@RequiredArgsConstructor
public class AuthChannelInterceptor implements ChannelInterceptor {
    static final String GUEST = RoomPrincipal.class.getName();
    private final SocketRegistry sockets;
    private final JwtUtil jwt;
    private final MemberRepository members;

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        var accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null) return message;
        var command = accessor.getCommand();
        if (command == StompCommand.CONNECT || command == StompCommand.STOMP) {
            RoomPrincipal user = resolve(accessor);
            if (user == null || user.expired()) {
                sockets.close(accessor.getSessionId(), "Authentication required");
                return null;
            }
            accessor.setUser(user);
            sockets.authenticated(accessor.getSessionId(), user.expiresAt());
        }
        if ((command == StompCommand.SUBSCRIBE || command == StompCommand.SEND)
                && (!(accessor.getUser() instanceof RoomPrincipal user) || user.expired())) {
            sockets.close(accessor.getSessionId(), "Session expired");
            return null;
        }
        return message;
    }

    private RoomPrincipal resolve(StompHeaderAccessor accessor) {
        String authorization = accessor.getFirstNativeHeader("Authorization");
        if (authorization == null) {
            return accessor.getSessionAttributes() != null
                    && accessor.getSessionAttributes().get(GUEST) instanceof RoomPrincipal guest ? guest : null;
        }
        // A supplied member credential takes precedence, including when validation fails.
        accessor.removeNativeHeader("Authorization");
        String token = authorization.startsWith("Bearer ") ? authorization.substring(7) : authorization;
        try {
            var claims = jwt.readAccessClaims(token);
            if (claims.getSubject() == null || claims.getExpiration() == null
                    || !"access".equals(claims.get("typ"))) return null;
            UUID id = UUID.fromString(claims.getSubject());
            var expires = claims.getExpiration().toInstant();
            return members.findById(id).map(member -> RoomPrincipal.member(member, expires)).orElse(null);
        } catch (JwtException | IllegalArgumentException e) {
            return null;
        }
    }
}
