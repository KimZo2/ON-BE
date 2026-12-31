package com.KimZo2.Back.domain.roomparticipation.repository;

import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JoinRepositoryTimeoutValidationTest {

    @Test
    void validatesJoinDeadlineStrictlyBelowCommandTimeout() {
        var repo = new JoinRepositoryImpl(mock(StringRedisTemplate.class), new DefaultRedisScript<>(), new ObjectMapper());

        ReflectionTestUtils.setField(repo, "joinDeadlineMs", 2000L);
        ReflectionTestUtils.setField(repo, "commandTimeoutMs", 2500L);
        assertThatCode(repo::validateTimeouts).doesNotThrowAnyException();

        ReflectionTestUtils.setField(repo, "joinDeadlineMs", 2500L);
        assertThatThrownBy(repo::validateTimeouts).isInstanceOf(IllegalStateException.class);

        ReflectionTestUtils.setField(repo, "joinDeadlineMs", 3000L);
        assertThatThrownBy(repo::validateTimeouts).isInstanceOf(IllegalStateException.class);

        ReflectionTestUtils.setField(repo, "joinDeadlineMs", 0L);
        assertThatThrownBy(repo::validateTimeouts).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void joinDeadlineUsesRedisServerTimeRegardlessOfAppClockSkew() {
        var redis = mock(StringRedisTemplate.class);
        var script = new DefaultRedisScript<String>("return ''", String.class);
        var repo = new JoinRepositoryImpl(redis, script, new ObjectMapper());
        ReflectionTestUtils.setField(repo, "liveTtl", 120);
        ReflectionTestUtils.setField(repo, "roomTtl", 360);
        ReflectionTestUtils.setField(repo, "joinDeadlineMs", 2000L);
        ReflectionTestUtils.setField(repo, "commandTimeoutMs", 2500L);

        // Simulate Redis clock 10 seconds behind App wall clock
        long redisServerNow = System.currentTimeMillis() - 10_000L;
        when(redis.execute(any(RedisCallback.class))).thenAnswer(inv -> {
            RedisCallback<Long> cb = inv.getArgument(0);
            RedisConnection conn = mock(RedisConnection.class);
            RedisServerCommands server = mock(RedisServerCommands.class);
            when(conn.serverCommands()).thenReturn(server);
            when(server.time(TimeUnit.MILLISECONDS)).thenReturn(redisServerNow);
            return cb.doInRedis(conn);
        });

        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        when(redis.execute(any(DefaultRedisScript.class), anyList(), argsCaptor.capture()))
                .thenReturn("{\"status\":\"OK\",\"count\":1}");

        UUID roomId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        String attemptId = UUID.randomUUID().toString();
        var principal = new RoomPrincipal(userId, "테스터", 1, true, Instant.now().plusSeconds(3600));

        // App `now` is +60s ahead of Redis server time
        repo.join(roomId, principal, "sess-1", redisServerNow + 60_000L, null, false, attemptId);

        Object[] captured = argsCaptor.getValue();
        // ARGV[14] (0-indexed 13) is deadline, ARGV[15] (0-indexed 14) is attemptId
        assertThat(captured[13]).isEqualTo(Long.toString(redisServerNow + 2000L));
        assertThat(captured[14]).isEqualTo(attemptId);
    }
}
