package com.KimZo2.Back.domain.guest;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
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
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

@Service
public class GuestSessions {
    private final GuestSessionRepository repository;
    private final SecureRandom random = new SecureRandom();
    private final boolean secure;
    private final String cookieName;
    private final Duration lifetime;

    public GuestSessions(GuestSessionRepository repository, Environment environment,
                         @Value("${app.guest.lifetime:7d}") Duration lifetime) {
        this.repository = repository;
        this.secure = !environment.matchesProfiles("local");
        this.cookieName = secure ? "__Host-on_session" : "on_session";
        this.lifetime = lifetime;
    }

    public Optional<GuestSession> find(HttpServletRequest request) {
        var cookie = WebUtils.getCookie(request, cookieName);
        if (cookie == null || !cookie.getValue().matches("[A-Za-z0-9_-]{43}")) return Optional.empty();
        return repository.findByTokenHashAndExpiresAtAfter(hash(cookie.getValue()), Instant.now());
    }

    public GuestSession getOrCreate(HttpServletRequest request, HttpServletResponse response) {
        return find(request).orElseGet(() -> {
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            GuestSession guest = repository.save(new GuestSession(hash(token),
                    "감자" + random.nextInt(1000, 10000), 1, Instant.now().plus(lifetime)));
            ResponseCookie cookie = ResponseCookie.from(cookieName, token)
                    .path("/").maxAge(lifetime).httpOnly(true).secure(secure).sameSite("Lax").build();
            response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
            return guest;
        });
    }

    @Scheduled(fixedDelay = 3600000)
    @Transactional
    public void deleteExpired() {
        repository.deleteByExpiresAtBefore(Instant.now());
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
