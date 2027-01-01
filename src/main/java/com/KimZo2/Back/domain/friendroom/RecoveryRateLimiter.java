package com.KimZo2.Back.domain.friendroom;

import com.KimZo2.Back.global.exception.CustomException;
import com.KimZo2.Back.global.exception.ErrorCode;
import com.KimZo2.Back.global.util.KeyFactory;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

@Component
@Slf4j
public class RecoveryRateLimiter {
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> rateLimitLua;
    private final int playerMaxAttempts;
    private final int ipMaxAttempts;
    private final int windowSeconds;
    private final Set<String> trustedProxies;

    public RecoveryRateLimiter(
            StringRedisTemplate redis,
            @Qualifier("ownerRecoveryRateLimitLua") DefaultRedisScript<Long> rateLimitLua,
            @Value("${app.friend-room.recovery.player-max-attempts:10}") int playerMaxAttempts,
            @Value("${app.friend-room.recovery.ip-max-attempts:30}") int ipMaxAttempts,
            @Value("${app.friend-room.recovery.window-seconds:600}") int windowSeconds,
            @Value("${app.friend-room.recovery.trusted-proxies:}") String trustedProxiesRaw
    ) {
        this.redis = redis;
        this.rateLimitLua = rateLimitLua;
        this.playerMaxAttempts = Math.max(1, playerMaxAttempts);
        this.ipMaxAttempts = Math.max(1, ipMaxAttempts);
        this.windowSeconds = Math.max(1, windowSeconds);
        this.trustedProxies = parseTrustedProxies(trustedProxiesRaw);
    }

    public record RateLimitDecision(boolean allowed, long retryAfterSeconds) {}

    public RateLimitDecision checkAndConsume(UUID playerId, String clientIp) {
        String ipKey = hashIp(clientIp == null || clientIp.isBlank() ? "unknown" : clientIp);
        try {
            Long retryAfter = redis.execute(
                    rateLimitLua,
                    List.of(KeyFactory.ownerRecoverPlayerRate(playerId), KeyFactory.ownerRecoverIpRate(ipKey)),
                    String.valueOf(playerMaxAttempts),
                    String.valueOf(ipMaxAttempts),
                    String.valueOf(windowSeconds)
            );
            if (retryAfter == null) {
                log.warn("Owner recovery rate limit returned null from Redis; failing closed");
                throw new CustomException(ErrorCode.RECOVERY_TEMPORARILY_UNAVAILABLE);
            }
            if (retryAfter > 0L) {
                return new RateLimitDecision(false, retryAfter);
            }
            return new RateLimitDecision(true, 0L);
        } catch (CustomException e) {
            throw e;
        } catch (DataAccessException e) {
            log.warn("Owner recovery rate limit unavailable due to Redis error; failing closed");
            throw new CustomException(ErrorCode.RECOVERY_TEMPORARILY_UNAVAILABLE);
        }
    }

    public String resolveClientIp(HttpServletRequest request) {
        if (request == null) return "unknown";
        String remote = normalizeIp(request.getRemoteAddr());
        if (remote == null) return "unknown";
        if (trustedProxies.isEmpty() || !trustedProxies.contains(remote)) {
            return remote;
        }
        Enumeration<String> headers = request.getHeaders("X-Forwarded-For");
        if (headers == null || !headers.hasMoreElements()) {
            return remote;
        }
        List<String> hops = new ArrayList<>();
        while (headers.hasMoreElements()) {
            String headerValue = headers.nextElement();
            if (headerValue == null) {
                continue;
            }
            for (String part : headerValue.split(",", -1)) {
                hops.add(part);
            }
        }
        if (hops.isEmpty()) {
            return remote;
        }
        for (int i = hops.size() - 1; i >= 0; i--) {
            String candidate = normalizeIp(hops.get(i));
            if (candidate == null) {
                // Malformed or empty hop in XFF: stop trusting further left hops.
                return remote;
            }
            if (!trustedProxies.contains(candidate)) {
                return candidate;
            }
        }
        return remote;
    }

    static Set<String> parseTrustedProxies(String raw) {
        if (raw == null || raw.isBlank()) return Set.of();
        Set<String> set = new HashSet<>();
        for (String token : raw.split(",")) {
            String normalized = normalizeIp(token);
            if (normalized != null) {
                set.add(normalized);
            }
        }
        return Collections.unmodifiableSet(set);
    }

    static String normalizeIp(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > 64) return null;
        // Guard against hostnames triggering DNS lookups: accept only numeric IP literals.
        if (!isIpLiteral(trimmed)) return null;
        try {
            return InetAddress.getByName(trimmed).getHostAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static boolean isIpLiteral(String s) {
        boolean hasColon = s.indexOf(':') >= 0;
        boolean hasDot = s.indexOf('.') >= 0;
        if (!hasColon && !hasDot) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex && c != '.' && c != ':') {
                return false;
            }
        }
        return true;
    }

    static String hashIp(String normalizedIp) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(normalizedIp.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
