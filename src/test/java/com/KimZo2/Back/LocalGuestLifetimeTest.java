package com.KimZo2.Back;

import com.KimZo2.Back.domain.guest.GuestSessionRepository;
import com.KimZo2.Back.domain.guest.GuestSessions;
import com.KimZo2.Back.global.config.SocketRegistry;
import com.KimZo2.Back.global.util.KeyFactory;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
@Import(LocalGuestLifetimeTest.TestTime.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LocalGuestLifetimeTest extends LocalRoomFixture {
    // The clock advances past real credentials. Every connection, including concurrent workers
    // and the embedded server, must use the same isolated schema with no public fallback.
    private static final String SCHEMA = "lifetime_" + UUID.randomUUID().toString().replace("-", "");

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.hikari.connection-init-sql", () ->
                "create schema if not exists " + SCHEMA + "; set search_path to " + SCHEMA);
        properties.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @AfterAll
    static void removeFixtureSchema(@Autowired JdbcTemplate db) {
        assertThat(db.queryForObject("select current_schema()", String.class)).isEqualTo(SCHEMA);
        db.execute("drop schema " + SCHEMA + " cascade");
    }

    @TestConfiguration
    static class TestTime {
        @Bean @Primary
        AdjustableClock adjustableClock() { return new AdjustableClock(); }
    }

    static class AdjustableClock extends Clock {
        volatile Instant time = Instant.now();
        public Instant instant() { return time; }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(time, zone); }
    }

    @Autowired AdjustableClock clock;
    @Autowired GuestSessions sessions;
    @Autowired GuestSessionRepository credentials;
    @Autowired SocketRegistry registry;
    @Autowired TransactionTemplate tx;
    private static final Duration MONTH = Duration.ofDays(30);
    private Instant start;

    @BeforeEach
    void setClock() {
        assertThat(db.queryForObject("select current_schema()", String.class)).isEqualTo(SCHEMA);
        start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        clock.time = start;
    }

    private MockHttpServletResponse postSession(String suffix, Cookie... cookies) throws Exception {
        var request = post("/guest/session" + suffix).header("Origin", ORIGIN).header("X-ON-Guest", "1");
        if (cookies.length > 0) request.cookie(cookies);
        return mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
    }

    private UUID id(MockHttpServletResponse response) throws Exception {
        var data = json.readTree(response.getContentAsByteArray()).path("data");
        assertThat(data.size()).isEqualTo(3);
        var id = UUID.fromString(data.path("guestId").asText());
        if (!guestIds.contains(id)) guestIds.add(id);
        return id;
    }

    private Instant expiry(UUID player) {
        return db.queryForObject("select expires_at from guest_sessions where player_id = ?",
                Timestamp.class, player).toInstant();
    }

    private Instant lastSeen(UUID player) {
        return db.queryForObject("select last_seen_at from players where id = ?", Timestamp.class, player).toInstant();
    }

    private UUID sessionId(UUID player) {
        return db.queryForObject("select id from guest_sessions where player_id = ?", UUID.class, player);
    }

    private boolean exists(UUID player) {
        return db.queryForObject("select exists(select 1 from players where id = ?)", Boolean.class, player);
    }

    @Test
    void onlyExplicitVisitsRenewAndExclusiveDeadlineNeverRestoresAnExpiredCookie() throws Exception {
        var initial = postSession("?visit=1");
        var player = id(initial);
        var token = initial.getCookie("on_session");
        assertThat(token.getMaxAge()).isEqualTo(MONTH.toSeconds());
        assertThat(token.isHttpOnly()).isTrue();
        assertThat(sessionId(player)).isNotEqualTo(player);
        assertThat(lastSeen(player)).isEqualTo(start);
        assertThat(expiry(player)).isEqualTo(start.plus(MONTH));
        clock.time = start.plus(MONTH).minusNanos(1000);
        for (String suffix : List.of("", "?visit=0", "?visit=true")) {
            var ordinary = postSession(suffix, token);
            assertThat(id(ordinary)).isEqualTo(player);
            assertThat(ordinary.getHeader("Set-Cookie")).isNull();
        }
        mvc.perform(get("/room").cookie(token)).andExpect(status().isOk());
        assertThat(lastSeen(player)).isEqualTo(start);
        assertThat(expiry(player)).isEqualTo(start.plus(MONTH));
        var visit = postSession("?visit=1", token);
        assertThat(id(visit)).isEqualTo(player);
        assertThat(visit.getCookie("on_session").getMaxAge()).isEqualTo(MONTH.toSeconds());
        assertThat(expiry(player)).isEqualTo(clock.time.plus(MONTH));
        assertThat(lastSeen(player)).isEqualTo(clock.time);
        clock.time = expiry(player);
        mvc.perform(get("/room").cookie(token)).andExpect(status().isUnauthorized());
        var replacement = postSession("?visit=1", token);
        assertThat(id(replacement)).isNotEqualTo(player);
        assertThat(expiry(player)).isEqualTo(clock.time);
        assertThat(id(postSession("?visit=1", new Cookie("on_session", player.toString())))).isNotEqualTo(player);
        assertThat(id(postSession(""))).isNotEqualTo(player);
    }

    @Test
    void legacyCookieRetainsSevenDayDeadlineUntilVisitAndPlayerProfileIsAuthoritative() throws Exception {
        var guest = issue();
        db.update("update guest_sessions set id = player_id, expires_at = ? where player_id = ?",
                Timestamp.from(start.plus(Duration.ofDays(7))), guest.id());
        db.update("update players set nickname = '이전감자', avatar = 4 where id = ?", guest.id());
        clock.time = start.plus(Duration.ofDays(6));
        var read = postSession("", guest.cookie());
        assertThat(id(read)).isEqualTo(guest.id());
        assertThat(read.getHeader("Set-Cookie")).isNull();
        assertThat(expiry(guest.id())).isEqualTo(start.plus(Duration.ofDays(7)));
        var renewed = postSession("?visit=1", guest.cookie());
        assertThat(id(renewed)).isEqualTo(guest.id());
        assertThat(json.readTree(renewed.getContentAsByteArray()).at("/data/nickname").asText()).isEqualTo("이전감자");
        assertThat(json.readTree(renewed.getContentAsByteArray()).at("/data/avatar").asInt()).isEqualTo(4);
        assertThat(expiry(guest.id())).isEqualTo(clock.time.plus(MONTH));
        assertThat(renewed.getCookie("on_session").getMaxAge()).isEqualTo(MONTH.toSeconds());
    }

    @Test
    void collectorRemovesOnlyInactiveUnlinkedPlayersWithoutAnyLiveSession() throws Exception {
        var expired = issue();
        var recent = issue();
        var multi = issue();
        var other = issue();
        var member = members.findByProviderAndProviderId("github", "on-local-1").orElseThrow();
        tx.executeWithoutResult(transaction -> {
            // Roll back the deliberately aged member and the whole cleanup fixture after assertions.
            transaction.setRollbackOnly();
            for (UUID player : List.of(expired.id(), recent.id(), multi.id(), member.getId())) {
                db.update("update players set last_seen_at = ? where id = ?",
                        Timestamp.from(start.minus(MONTH)), player);
                db.update("update guest_sessions set expires_at = ? where player_id = ?", Timestamp.from(start), player);
            }
            db.update("update players set last_seen_at = ? where id = ?",
                    Timestamp.from(start.minus(MONTH).plusNanos(1000)), recent.id());
            db.update("""
                    insert into guest_sessions(id, player_id, nickname, avatar, token_hash, expires_at)
                    values (?, ?, '별도세션', 1, ?, ?)
                    """, UUID.randomUUID(), multi.id(), UUID.randomUUID().toString(), Timestamp.from(start.plusSeconds(1)));
            sessions.deleteExpired();
            sessions.deleteExpired();
            assertThat(exists(expired.id())).isFalse();
            assertThat(exists(recent.id())).isTrue();
            assertThat(exists(member.getId())).isTrue();
            assertThat(exists(multi.id())).isTrue();
            assertThat(expiry(multi.id())).isEqualTo(start.plusSeconds(1));
            assertThat(exists(other.id())).isTrue();
            assertThat(db.queryForObject("select count(*) from guest_sessions where player_id = ?",
                    Integer.class, recent.id())).isZero();
        });
    }

    @Test
    void renewalHoldingPlayerLockSurvivesCleanupAndTheSocketReadsTheCommittedDeadline() throws Exception {
        var guest = issue();
        UUID player = guest.id(), credential = sessionId(player);
        db.update("update players set last_seen_at = ? where id = ?", Timestamp.from(start.minus(MONTH)), player);
        db.update("update guest_sessions set expires_at = ? where player_id = ?", Timestamp.from(start.plusSeconds(1)), player);
        var updated = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var renewal = pool.submit(() -> tx.execute(transaction -> {
                try {
                    var response = postSession("?visit=1", guest.cookie());
                    updated.countDown();
                    assertThat(commit.await(5, TimeUnit.SECONDS)).isTrue();
                    return response;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
            try {
                assertThat(updated.await(3, TimeUnit.SECONDS)).isTrue();
                clock.time = start.plusSeconds(1);
                var waiting = pool.submit(() -> credentials.deadline(credential, player));
                assertThatThrownBy(() -> waiting.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                sessions.deleteExpired();
                commit.countDown();
                assertThat(id(renewal.get(3, TimeUnit.SECONDS))).isEqualTo(player);
                assertThat(waiting.get(3, TimeUnit.SECONDS)).contains(start.plus(MONTH));
                sessions.deleteExpired();
                assertThat(expiry(player)).isEqualTo(start.plus(MONTH));
                assertThat(lastSeen(player)).isEqualTo(start);
            } finally {
                commit.countDown();
            }
        }
    }

    @Test
    void simultaneousVisitsKeepOneSessionAndCleanupWinningAtDeadlineCannotBeUndone() throws Exception {
        var guest = issue();
        var session = sessionId(guest.id());
        clock.time = start.plusSeconds(60);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var barrier = new CyclicBarrier(2);
            Callable<MockHttpServletResponse> visit = () -> {
                barrier.await(3, TimeUnit.SECONDS);
                return postSession("?visit=1", guest.cookie());
            };
            var first = pool.submit(visit);
            var second = pool.submit(visit);
            assertThat(id(first.get(4, TimeUnit.SECONDS))).isEqualTo(guest.id());
            assertThat(id(second.get(4, TimeUnit.SECONDS))).isEqualTo(guest.id());
            assertThat(sessionId(guest.id())).isEqualTo(session);
            db.update("update players set last_seen_at = ? where id = ?", Timestamp.from(clock.time.minus(MONTH)), guest.id());
            db.update("update guest_sessions set expires_at = ? where player_id = ?", Timestamp.from(clock.time), guest.id());
            var later = tx.execute(transaction -> {
                sessions.deleteExpired();
                var request = pool.submit(() -> postSession("?visit=1", guest.cookie()));
                assertThatThrownBy(() -> request.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                return request;
            });
            assertThat(id(later.get(3, TimeUnit.SECONDS))).isNotEqualTo(guest.id());
            assertThat(exists(guest.id())).isFalse();
        }
    }

    @Test
    void visitKeepsTheOpenSocketUntilTheNewDeadlineAndPingDoesNotExtendIt() throws Exception {
        var guest = issue();
        db.update("update guest_sessions set expires_at = ? where player_id = ?",
                Timestamp.from(start.plusSeconds(3)), guest.id());
        var socket = connect(guest, null);
        UUID room = study.ids().getFirst();
        var approval = join(socket, room, listen(socket, "/user/queue/join"));
        assertThat(approval.path("userId").asText()).isEqualTo(guest.id().toString());
        var snapshots = listen(socket, "/user/queue/pos-snapshot");
        clock.time = start.plusSeconds(2);
        assertThat(id(postSession("?visit=1", guest.cookie()))).isEqualTo(guest.id());
        Instant deadline = clock.time.plus(MONTH);
        clock.time = start.plusSeconds(3);
        registry.expireSessions();
        socket.send("/app/room/" + room + "/ping", Map.of());
        socket.send("/app/room/" + room + "/sync", Map.of());
        assertThat(receive(snapshots).findValuesAsText("userId")).contains(guest.id().toString());
        assertThat(expiry(guest.id())).isEqualTo(deadline);
        assertThat(socket.isConnected()).isTrue();
        clock.time = deadline;
        registry.expireSessions();
        await().until(() -> !socket.isConnected());
        await().until(() -> !redis.opsForSet().isMember(KeyFactory.roomMembers(room), guest.id().toString()));
        mvc.perform(get("/room").cookie(guest.cookie())).andExpect(status().isUnauthorized());
    }

    @Test
    void replacementCredentialUsesTheSamePlayerThroughHttpStompRedisAndReconnect() throws Exception {
        var guest = issue();
        UUID player = guest.id(), credential = sessionId(player);
        UUID room = study.ids().getFirst();
        String app = "/app/room/" + room;
        var oldSocket = connect(guest, null);
        var old = join(oldSocket, room, listen(oldSocket, "/user/queue/join"));
        assertThat(old.path("userId").asText()).isEqualTo(player.toString());
        var acks = listen(oldSocket, "/user/queue/move-ack");
        oldSocket.send(app + "/move", Map.of("x", 2111, "y", 536, "direction", "left", "seq", 62, "isMoving", false));
        assertThat(receive(acks).path("appliedSeq").asLong()).isEqualTo(62);
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(room), player.toString())).isTrue();
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(room), credential.toString())).isFalse();

        // Simulate a server-issued successor credential. No client API accepts a player ID to claim it.
        var successor = issue();
        db.update("update guest_sessions set player_id = ? where player_id = ?", player, successor.id());
        db.update("update guest_sessions set expires_at = ? where id = ?", Timestamp.from(start), credential);
        var same = issue(successor.cookie());
        assertThat(same.id()).isEqualTo(player);
        assertThat(same.nickname()).isEqualTo(guest.nickname());
        mvc.perform(get("/room").cookie(guest.cookie())).andExpect(status().isUnauthorized());
        var next = connect(same, null);
        var resumed = join(next, room, listen(next, "/user/queue/join"));
        assertThat(resumed.path("message").asText()).isEqualTo("ALREADY");
        assertThat(resumed.path("userId").asText()).isEqualTo(player.toString());
        assertThat(resumed.path("count")).isEqualTo(old.path("count"));
        await().until(() -> !oldSocket.isConnected());
        next.disconnect();
        await().until(() -> !redis.opsForHash().hasKey(KeyFactory.roomSessions(room), player.toString()));
        var back = connect(same, null);
        var rejoin = join(back, room, listen(back, "/user/queue/join"));
        assertThat(rejoin.path("message").asText()).isEqualTo("ALREADY");
        assertThat(rejoin.path("count")).isEqualTo(old.path("count"));
        var snapshots = listen(back, "/user/queue/pos-snapshot");
        back.send(app + "/sync", Map.of());
        boolean restored = false;
        for (var position : receive(snapshots).path("positions")) {
            if (position.path("userId").asText().equals(player.toString())) {
                assertThat(position.path("seq").asLong()).isEqualTo(62);
                assertThat(position.path("x").asInt()).isEqualTo(2111);
                restored = true;
            }
        }
        assertThat(restored).isTrue();
        assertThat(redis.opsForHash().hasKey(KeyFactory.roomPos(room), player.toString())).isTrue();
        back.send(app + "/leave", Map.of());
        await().until(() -> !redis.hasKey(KeyFactory.userRoom(player)));
    }
}
