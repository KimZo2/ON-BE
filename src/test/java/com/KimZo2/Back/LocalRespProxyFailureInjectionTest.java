package com.KimZo2.Back;

import com.KimZo2.Back.domain.study.RoomLayout;
import com.KimZo2.Back.domain.study.RoomLayouts;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
@TestPropertySource(properties = {
        "app.friend-room.enabled=true",
        // Test-only 32-byte key for isolated local test suite.
        "app.friend-room.invite-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class LocalRespProxyFailureInjectionTest extends LocalRoomFixture {
    private static final RespDelayProxy PROXY = startProxy();

    private static RespDelayProxy startProxy() {
        String host = System.getenv().getOrDefault("SPRING_DATA_REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("SPRING_DATA_REDIS_PORT", "16379"));
        try {
            return new RespDelayProxy(host, port);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to start RESP delay proxy", e);
        }
    }

    @DynamicPropertySource
    static void registerProxyPort(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", PROXY::localPort);
    }

    @AfterAll
    static void stopProxy() {
        PROXY.close();
    }

    @Autowired RoomLayouts layouts;
    private final List<UUID> friendRoomIds = new CopyOnWriteArrayList<>();

    @AfterEach
    void cleanup() {
        PROXY.reset();
        for (UUID id : friendRoomIds) {
            redis.delete(List.of(
                    KeyFactory.roomMeta(id), KeyFactory.roomMembers(id), KeyFactory.roomPos(id),
                    KeyFactory.roomSeen(id), KeyFactory.roomNicknames(id), KeyFactory.roomSessions(id),
                    KeyFactory.roomMeta(id) + ":grace", KeyFactory.roomMeta(id) + ":moveBudget"
            ));
            redis.opsForSet().remove(KeyFactory.roomActive(), id.toString());
            redis.opsForZSet().remove(KeyFactory.roomHot(), id.toString());
            redis.opsForZSet().remove(KeyFactory.roomPublic(), id.toString());
            db.update("delete from rooms where id = ?", id);
        }
        friendRoomIds.clear();
    }

    private record CreatedFriend(UUID roomId, String inviteToken) {}

    private CreatedFriend createFriendRoom(Guest owner, String name, int max) throws Exception {
        var res = mvc.perform(post("/guest/rooms").cookie(owner.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", name, "maxParticipants", max))))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        JsonNode data = json.readTree(res.getContentAsByteArray()).path("data");
        UUID roomId = UUID.fromString(data.path("roomId").asText());
        friendRoomIds.add(roomId);
        return new CreatedFriend(roomId, data.path("inviteToken").asText());
    }

    @Test
    void realRespProxyRequestDelayAfterTimeHitsLuaDeadlineAndPreservesRoom() throws Exception {
        Guest owner = issue();
        Guest switcher = issue();
        UUID schoolRoom = study.ids().getFirst();
        var targetRoom = createFriendRoom(owner, "프록시요청지연방", 4);

        var s1 = connect(switcher, null);
        var joinQ = listen(s1, "/user/queue/join");
        s1.send("/app/room/" + schoolRoom + "/join", Map.of());
        assertThat(receive(joinQ).path("message").asText()).isEqualTo("OK");

        var moveQ = listen(s1, "/user/queue/move-ack");
        var studyQ = listen(s1, "/user/queue/study");
        s1.send("/app/room/" + schoolRoom + "/move", Map.of("x", 1843.52, "y", 284.0, "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(moveQ).path("ok").asBoolean()).isTrue();
        s1.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        var sat = receive(studyQ);
        assertThat(sat.path("code").asText()).isEqualTo("OK");
        long initialRoomMs = sat.at("/me/roomMs").asLong();

        // Delay ONLY the EVALSHA JOIN request by 2200ms (> 2000ms joinDeadlineMs, < 2500ms commandTimeoutMs)
        // AFTER Redis TIME has already returned cleanly.
        PROXY.armRequestDelay(targetRoom.roomId().toString(), 2200L);
        try {
            s1.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
            JsonNode reply = joinQ.poll(5, TimeUnit.SECONDS);
            assertThat(reply).isNotNull();
            assertThat(reply.path("message").asText()).isEqualTo("ERROR");
            assertThat(PROXY.triggeredCount()).isEqualTo(1);
        } finally {
            PROXY.reset();
        }

        try {
            Thread.sleep(1500);
            assertThat(s1.isConnected()).isTrue();
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom.toString());
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(targetRoom.roomId()), switcher.id().toString())).isFalse();
            s1.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            var sync = receive(studyQ);
            assertThat(sync.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(sync.at("/me/seatId").asInt()).isEqualTo(1);
            assertThat(sync.at("/me/roomMs").asLong()).isGreaterThan(initialRoomMs);
        } finally {
            if (s1.isConnected()) {
                s1.send("/app/room/" + schoolRoom + "/leave", Map.of());
                Thread.sleep(150);
                s1.disconnect();
            }
        }
    }

    @Test
    void realRespProxyTwoSocketResponseStallWithConcurrentPingPreservesS1SocketSeatAndClock() throws Exception {
        Guest owner = issue();
        Guest switcher = issue();
        UUID schoolRoom = study.ids().getFirst();
        var targetRoom = createFriendRoom(owner, "프록시2소켓응답지연방", 4);

        var s1 = connect(switcher, null);
        var s1JoinQ = listen(s1, "/user/queue/join");
        s1.send("/app/room/" + schoolRoom + "/join", Map.of());
        assertThat(receive(s1JoinQ).path("message").asText()).isEqualTo("OK");

        var moveQ = listen(s1, "/user/queue/move-ack");
        var studyQ = listen(s1, "/user/queue/study");
        s1.send("/app/room/" + schoolRoom + "/move", Map.of("x", 1843.52, "y", 284.0, "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(moveQ).path("ok").asBoolean()).isTrue();
        s1.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        var sat = receive(studyQ);
        assertThat(sat.path("code").asText()).isEqualTo("OK");
        long initialRoomMs = sat.at("/me/roomMs").asLong();

        var s2 = connect(switcher, null);
        var s2JoinQ = listen(s2, "/user/queue/join");
        CountDownLatch responseStalling = new CountDownLatch(1);
        // Forward EVALSHA JOIN immediately to Redis (so Redis commits JOIN B & releases schoolRoom),
        // then stall the RESP response bytes for 2700ms (> 2500ms Lettuce commandTimeoutMs).
        PROXY.armResponseDelay(targetRoom.roomId().toString(), 2700L, responseStalling);
        try {
            s2.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
            assertThat(responseStalling.await(3, TimeUnit.SECONDS)).isTrue();
            // While S2 JOIN is committed on Redis and stalled on the response wire (t ~ 500ms and 1000ms),
            // S1 sends real heartbeats through SubscribeGuard -> RoomConnections.authorized().
            Thread.sleep(500);
            s1.send("/app/room/" + schoolRoom + "/ping", Map.of());
            Thread.sleep(500);
            s1.send("/app/room/" + schoolRoom + "/ping", Map.of());

            JsonNode s2Reply = s2JoinQ.poll(5, TimeUnit.SECONDS);
            assertThat(s2Reply).isNotNull();
            assertThat(s2Reply.path("message").asText()).isEqualTo("ERROR");
            assertThat(PROXY.triggeredCount()).isEqualTo(1);
        } finally {
            PROXY.reset();
            s2.disconnect();
        }

        // Wait past stalled response arrival + StudyService.tick() reconcile
        try {
            Thread.sleep(1800);
            assertThat(s1.isConnected()).isTrue();
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom.toString());
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(schoolRoom), switcher.id().toString())).isTrue();
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(targetRoom.roomId()), switcher.id().toString())).isFalse();
            s1.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            var sync = receive(studyQ);
            assertThat(sync.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(sync.at("/me/seatId").asInt()).isEqualTo(1);
            assertThat(sync.at("/me/roomMs").asLong()).isGreaterThan(initialRoomMs);
        } finally {
            if (s1.isConnected()) {
                s1.send("/app/room/" + schoolRoom + "/leave", Map.of());
                Thread.sleep(150);
                s1.disconnect();
            }
        }
    }

    @Test
    void realRespProxyResponseStallPreventsCapacityOverflowInTwoPersonRoom() throws Exception {
        Guest u1 = issue();
        Guest u2 = issue();
        Guest u3 = issue();
        var roomA = createFriendRoom(u1, "정원2인방A", 2);
        var roomB = createFriendRoom(u1, "전환대상방B", 4);
        RoomLayout layoutA = layouts.require("club-solo-v1-2");
        RoomLayout.SeatPoint seat1 = layoutA.seats().get(1);

        var s1 = connect(u1, null);
        var j1 = listen(s1, "/user/queue/join");
        s1.send("/app/room/" + roomA.roomId() + "/join", Map.of());
        assertThat(receive(j1).path("message").asText()).isEqualTo("OK");

        var move1 = listen(s1, "/user/queue/move-ack");
        var study1 = listen(s1, "/user/queue/study");
        s1.send("/app/room/" + roomA.roomId() + "/move", Map.of("x", seat1.accessX(), "y", seat1.accessY(), "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(move1).path("ok").asBoolean()).isTrue();
        s1.send("/app/room/" + roomA.roomId() + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        var sat1 = receive(study1);
        assertThat(sat1.path("code").asText()).isEqualTo("OK");
        long initialRoomMs = sat1.at("/me/roomMs").asLong();

        var s2 = connect(u2, null);
        var j2 = listen(s2, "/user/queue/join");
        s2.send("/app/room/" + roomA.roomId() + "/join", Map.of("inviteToken", roomA.inviteToken()));
        assertThat(receive(j2).path("message").asText()).isEqualTo("OK");
        assertThat(redis.opsForSet().size(KeyFactory.roomMembers(roomA.roomId()))).isEqualTo(2L);

        var s3 = connect(u3, null);
        var j3 = listen(s3, "/user/queue/join");

        // Stall U1's JOIN roomB response for 2700ms AFTER Redis commits JOIN B (releasing U1 from roomA -> 1/2).
        PROXY.armResponseDelay(roomB.roomId().toString(), 2700L, null);
        try {
            s1.send("/app/room/" + roomB.roomId() + "/join", Map.of());
            JsonNode u1Err = j1.poll(5, TimeUnit.SECONDS);
            assertThat(u1Err).isNotNull();
            assertThat(u1Err.path("message").asText()).isEqualTo("ERROR");
            assertThat(PROXY.triggeredCount()).isEqualTo(1);
        } finally {
            PROXY.reset();
        }

        // Wait briefly for the 2700ms stalled response byte to clear the single Redis connection (~300ms),
        // then U3 immediately attempts to join roomA BEFORE StudyService.tick() runs.
        Thread.sleep(350);
        s3.send("/app/room/" + roomA.roomId() + "/join", Map.of("inviteToken", roomA.inviteToken()));
        JsonNode u3Reply = j3.poll(5, TimeUnit.SECONDS);
        assertThat(u3Reply).isNotNull();
        assertThat(u3Reply.path("message").asText()).isEqualTo("FULL");

        // Verify strict 2/2 capacity invariant and U1's preserved room, seat, and focus clock
        Thread.sleep(1200);
        assertThat(redis.opsForSet().size(KeyFactory.roomMembers(roomA.roomId()))).isEqualTo(2L);
        assertThat(redis.opsForHash().get(KeyFactory.roomMeta(roomA.roomId()), "roomCurrentPersonCnt")).isEqualTo("2");
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(roomA.roomId()), u1.id().toString())).isTrue();
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(roomA.roomId()), u2.id().toString())).isTrue();
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(roomA.roomId()), u3.id().toString())).isFalse();
        assertThat(s1.isConnected()).isTrue();
        s1.send("/app/room/" + roomA.roomId() + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
        var sync1 = receive(study1);
        assertThat(sync1.at("/me/state").asText()).isEqualTo("FOCUS");
        assertThat(sync1.at("/me/seatId").asInt()).isEqualTo(1);
        assertThat(sync1.at("/me/roomMs").asLong()).isGreaterThan(initialRoomMs);
    }

    /**
     * Minimal transparent RESP TCP proxy that can inject one-shot request or response delays
     * specifically on EVALSHA/EVAL JOIN commands targeting a given roomId.
     */
    static final class RespDelayProxy implements AutoCloseable {
        private final String upstreamHost;
        private final int upstreamPort;
        private final ServerSocket server;
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicReference<String> matchToken = new AtomicReference<>();
        private final AtomicLong requestDelayMs = new AtomicLong(0);
        private final AtomicLong responseDelayMs = new AtomicLong(0);
        private final AtomicBoolean armed = new AtomicBoolean(false);
        private final AtomicInteger triggered = new AtomicInteger(0);
        private final AtomicReference<CountDownLatch> onDelayStart = new AtomicReference<>();

        RespDelayProxy(String upstreamHost, int upstreamPort) throws IOException {
            this.upstreamHost = upstreamHost;
            this.upstreamPort = upstreamPort;
            this.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            executor.submit(this::acceptLoop);
        }

        int localPort() {
            return server.getLocalPort();
        }

        void armRequestDelay(String roomId, long delayMs) {
            matchToken.set(roomId);
            requestDelayMs.set(delayMs);
            responseDelayMs.set(0);
            onDelayStart.set(null);
            triggered.set(0);
            armed.set(true);
        }

        void armResponseDelay(String roomId, long delayMs, CountDownLatch delayStartedLatch) {
            matchToken.set(roomId);
            requestDelayMs.set(0);
            responseDelayMs.set(delayMs);
            onDelayStart.set(delayStartedLatch);
            triggered.set(0);
            armed.set(true);
        }

        int triggeredCount() {
            return triggered.get();
        }

        void reset() {
            armed.set(false);
            matchToken.set(null);
            requestDelayMs.set(0);
            responseDelayMs.set(0);
            onDelayStart.set(null);
        }

        private void acceptLoop() {
            while (!closed.get()) {
                try {
                    Socket client = server.accept();
                    executor.submit(() -> handleConnection(client));
                } catch (IOException ignored) {
                    if (closed.get()) break;
                }
            }
        }

        private void handleConnection(Socket client) {
            try (client; Socket upstream = new Socket(upstreamHost, upstreamPort)) {
                client.setTcpNoDelay(true);
                upstream.setTcpNoDelay(true);
                BlockingQueue<Long> pendingResponseDelays = new LinkedBlockingQueue<>();

                Future<?> c2u = executor.submit(() -> {
                    try {
                        InputStream in = client.getInputStream();
                        OutputStream out = upstream.getOutputStream();
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            String chunk = new String(buf, 0, n, StandardCharsets.ISO_8859_1);
                            String token = matchToken.get();
                            boolean matchesJoin = token != null
                                    && (chunk.contains("EVALSHA") || chunk.contains("evalsha") || chunk.contains("EVAL"))
                                    && chunk.contains("JOIN")
                                    && chunk.contains(token);
                            if (matchesJoin && armed.compareAndSet(true, false)) {
                                triggered.incrementAndGet();
                                long reqDelay = requestDelayMs.get();
                                long resDelay = responseDelayMs.get();
                                if (reqDelay > 0) {
                                    CountDownLatch latch = onDelayStart.get();
                                    if (latch != null) latch.countDown();
                                    Thread.sleep(reqDelay);
                                }
                                if (resDelay > 0) {
                                    pendingResponseDelays.offer(resDelay);
                                }
                            }
                            out.write(buf, 0, n);
                            out.flush();
                        }
                    } catch (Exception ignored) {
                    } finally {
                        try { upstream.shutdownOutput(); } catch (IOException ignored) {}
                    }
                });

                Future<?> u2c = executor.submit(() -> {
                    try {
                        InputStream in = upstream.getInputStream();
                        OutputStream out = client.getOutputStream();
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            Long delay = pendingResponseDelays.poll();
                            if (delay != null && delay > 0) {
                                CountDownLatch latch = onDelayStart.get();
                                if (latch != null) latch.countDown();
                                Thread.sleep(delay);
                            }
                            out.write(buf, 0, n);
                            out.flush();
                        }
                    } catch (Exception ignored) {
                    } finally {
                        try { client.shutdownOutput(); } catch (IOException ignored) {}
                    }
                });

                c2u.get();
                u2c.get();
            } catch (Exception ignored) {
            }
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                try { server.close(); } catch (IOException ignored) {}
                executor.shutdownNow();
            }
        }
    }
}
