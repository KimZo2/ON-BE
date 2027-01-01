package com.KimZo2.Back.domain.friendroom;

import com.KimZo2.Back.global.exception.CustomException;
import com.KimZo2.Back.global.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RecoveryRateLimiterTest {

    @Test
    void ignoresXForwardedForWhenNoTrustedProxyConfigured() {
        var limiter = new RecoveryRateLimiter(null, null, 10, 30, 600, "");
        var req = new MockHttpServletRequest();
        req.setRemoteAddr("198.51.100.10");
        req.addHeader("X-Forwarded-For", "203.0.113.5");
        assertThat(limiter.resolveClientIp(req)).isEqualTo("198.51.100.10");
    }

    @Test
    void usesRightmostUntrustedHopOnlyWhenDirectPeerIsTrustedProxy() {
        var limiter = new RecoveryRateLimiter(null, null, 10, 30, 600, "127.0.0.1, 10.0.0.1");

        var directUntrusted = new MockHttpServletRequest();
        directUntrusted.setRemoteAddr("198.51.100.20");
        directUntrusted.addHeader("X-Forwarded-For", "203.0.113.7");
        assertThat(limiter.resolveClientIp(directUntrusted)).isEqualTo("198.51.100.20");

        var viaTrusted = new MockHttpServletRequest();
        viaTrusted.setRemoteAddr("127.0.0.1");
        viaTrusted.addHeader("X-Forwarded-For", "1.2.3.4, 203.0.113.9, 10.0.0.1");
        assertThat(limiter.resolveClientIp(viaTrusted)).isEqualTo("203.0.113.9");

        var spoofedMalformed = new MockHttpServletRequest();
        spoofedMalformed.setRemoteAddr("127.0.0.1");
        spoofedMalformed.addHeader("X-Forwarded-For", "203.0.113.9, evil.example.com");
        assertThat(limiter.resolveClientIp(spoofedMalformed)).isEqualTo("127.0.0.1");
    }

    @Test
    void combinesMultipleXForwardedForHeadersAndWalksTrustedChainFromRight() {
        var limiter = new RecoveryRateLimiter(null, null, 10, 30, 600, "127.0.0.1, 10.0.0.1");

        var multiHeaderSpoofed = new MockHttpServletRequest();
        multiHeaderSpoofed.setRemoteAddr("127.0.0.1");
        multiHeaderSpoofed.addHeader("X-Forwarded-For", "198.51.100.99");
        multiHeaderSpoofed.addHeader("X-Forwarded-For", "203.0.113.77");
        assertThat(limiter.resolveClientIp(multiHeaderSpoofed)).isEqualTo("203.0.113.77");

        var multiHeaderTrustedChain = new MockHttpServletRequest();
        multiHeaderTrustedChain.setRemoteAddr("127.0.0.1");
        multiHeaderTrustedChain.addHeader("X-Forwarded-For", "1.2.3.4, 203.0.113.77");
        multiHeaderTrustedChain.addHeader("X-Forwarded-For", "10.0.0.1");
        assertThat(limiter.resolveClientIp(multiHeaderTrustedChain)).isEqualTo("203.0.113.77");

        var multiHeaderMalformedRight = new MockHttpServletRequest();
        multiHeaderMalformedRight.setRemoteAddr("127.0.0.1");
        multiHeaderMalformedRight.addHeader("X-Forwarded-For", "203.0.113.77");
        multiHeaderMalformedRight.addHeader("X-Forwarded-For", "evil.example.com, 10.0.0.1");
        assertThat(limiter.resolveClientIp(multiHeaderMalformedRight)).isEqualTo("127.0.0.1");

        var multiHeaderEmptyRight = new MockHttpServletRequest();
        multiHeaderEmptyRight.setRemoteAddr("127.0.0.1");
        multiHeaderEmptyRight.addHeader("X-Forwarded-For", "203.0.113.77");
        multiHeaderEmptyRight.addHeader("X-Forwarded-For", "");
        assertThat(limiter.resolveClientIp(multiHeaderEmptyRight)).isEqualTo("127.0.0.1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void failsClosedWithServiceUnavailableOnRedisDataAccessErrorAndNullResult() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        var limiter = new RecoveryRateLimiter(redis, script, 10, 30, 600, "");

        when(redis.execute(any(DefaultRedisScript.class), anyList(), any(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("redis down"));
        assertThatThrownBy(() -> limiter.checkAndConsume(UUID.randomUUID(), "203.0.113.10"))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.RECOVERY_TEMPORARILY_UNAVAILABLE);

        when(redis.execute(any(DefaultRedisScript.class), anyList(), any(), any(), any()))
                .thenReturn(null);
        assertThatThrownBy(() -> limiter.checkAndConsume(UUID.randomUUID(), "203.0.113.10"))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.RECOVERY_TEMPORARILY_UNAVAILABLE);
    }
}
