package com.KimZo2.Back.domain.guest;

import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.WebUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

@Service
public class GuestSessions {
    public record Renewed(UUID sessionId, Instant expiresAt) {}

    private static final Duration RETENTION = Duration.ofDays(30);
    private final GuestSessionRepository repository;
    private final Clock clock;
    private final ApplicationEventPublisher events;
    private final SecureRandom random = new SecureRandom();
    private final boolean secure;
    private final String cookieName;
    private final Duration lifetime;

    public GuestSessions(GuestSessionRepository repository, Environment environment, Clock clock,
                         ApplicationEventPublisher events, @Value("${app.guest.lifetime:30d}") Duration lifetime) {
        this.repository = repository;
        this.clock = clock;
        this.events = events;
        this.secure = !environment.matchesProfiles("local");
        this.cookieName = secure ? "__Host-on_session" : "on_session";
        this.lifetime = lifetime;
    }

    private Optional<String> token(HttpServletRequest request) {
        var cookie = WebUtils.getCookie(request, cookieName);
        if (cookie == null || !cookie.getValue().matches("[A-Za-z0-9_-]{43}")) return Optional.empty();
        return Optional.of(cookie.getValue());
    }

    public Optional<RoomPrincipal> findPrincipal(HttpServletRequest request) {
        return token(request).flatMap(value -> repository.find(hash(value), clock.instant().truncatedTo(ChronoUnit.MICROS)))
                .map(guest -> RoomPrincipal.guest(guest, clock,
                        () -> repository.deadline(guest.sessionId(), guest.playerId())));
    }

    @Transactional
    public GuestSession getOrCreate(HttpServletRequest request, HttpServletResponse response, boolean visit) {
        String token = token(request).orElse(null);
        String hash = token == null ? null : hash(token);
        if (visit && hash != null) repository.lockPlayer(hash);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        GuestSession guest = hash == null ? null : repository.find(hash, now).orElse(null);
        if (guest != null) {
            if (!visit) return guest;
            // Concurrent tabs keep the same credential. Only a committed visit may extend a live socket.
            guest = new GuestSession(guest.sessionId(), guest.playerId(), guest.nickname(), guest.avatar(), now.plus(lifetime));
            repository.renew(guest, now);
            events.publishEvent(new Renewed(guest.sessionId(), guest.expiresAt()));
        } else {
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            guest = new GuestSession(UUID.randomUUID(), UUID.randomUUID(), "감자" + random.nextInt(1000, 10000),
                    1, now.plus(lifetime));
            repository.insert(guest, hash(token), now);
        }
        ResponseCookie cookie = ResponseCookie.from(cookieName, token)
                .path("/").maxAge(lifetime).httpOnly(true).secure(secure).sameSite("Lax").build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return guest;
    }

    @Scheduled(initialDelay = 3600000, fixedDelay = 3600000)
    @Transactional
    public void deleteExpired() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        repository.collect(now, now.minus(RETENTION));
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
