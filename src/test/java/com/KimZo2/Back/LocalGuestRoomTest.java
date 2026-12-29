package com.KimZo2.Back;

import com.KimZo2.Back.domain.guest.GuestRoom;
import com.KimZo2.Back.domain.guest.GuestSessionRepository;
import com.KimZo2.Back.domain.member.repository.MemberRepository;
import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.room.repository.RoomRepository;
import com.KimZo2.Back.domain.room.repository.RoomStoreRepositoryImpl;
import com.KimZo2.Back.domain.roomparticipation.repository.JoinRepository;
import com.KimZo2.Back.domain.roomparticipation.repository.RoomCleanUpRepository;
import com.KimZo2.Back.global.entity.Room;
import com.KimZo2.Back.global.jwt.JwtUtil;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.springframework.web.socket.sockjs.client.SockJsClient;
import org.springframework.web.socket.sockjs.client.WebSocketTransport;

import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
class LocalGuestRoomTest {
    private static final String ORIGIN = "http://localhost:3000";
    @LocalServerPort int port;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired GuestSessionRepository guests;
    @Autowired GuestRoom study;
    @Autowired MemberRepository members;
    @Autowired RoomRepository rooms;
    @Autowired JoinRepository joins;
    @Autowired RoomCleanUpRepository cleanup;
    @Autowired StringRedisTemplate redis;
    @Autowired JdbcTemplate db;
    @Autowired JwtUtil jwt;
    @MockitoSpyBean RoomStoreRepositoryImpl store;

    private final List<UUID> guestIds = new ArrayList<>();
    private final List<UUID> roomIds = new ArrayList<>();
    private final List<StompSession> sockets = new ArrayList<>();
    private final List<WebSocketStompClient> clients = new ArrayList<>();

    @AfterEach
    void cleanFixtures() {
        sockets.stream().filter(StompSession::isConnected).forEach(StompSession::disconnect);
        for (UUID id : guestIds) {
            await().until(() -> !Boolean.TRUE.equals(redis.opsForSet().isMember(
                    KeyFactory.roomMembers(study.getId()), id.toString())));
            guests.deleteById(id);
        }
        clients.forEach(WebSocketStompClient::stop);
        for (UUID id : roomIds) {
            rooms.findById(id).ifPresent(room -> {
                store.discard(room);
                rooms.deleteById(id);
            });
        }
    }

    record Guest(UUID id, Cookie cookie, String nickname) {}

    Guest issue(Cookie... cookies) throws Exception {
        var request = post("/guest/session").header("Origin", ORIGIN).header("X-ON-Guest", "1");
        if (cookies.length > 0) request.cookie(cookies);
        var response = mvc.perform(request).andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                .andExpect(jsonPath("$.isSuccess").value(true)).andReturn().getResponse();
        var profile = json.readTree(response.getContentAsByteArray()).path("data");
        assertThat(profile.size()).isEqualTo(3);
        assertThat(profile.path("avatar").asInt()).isEqualTo(1);
        UUID id = UUID.fromString(profile.path("guestId").asText());
        Cookie cookie = response.getCookie("on_session");
        if (cookie != null) {
            guestIds.add(id);
            assertThat(cookie.isHttpOnly()).isTrue();
            assertThat(cookie.getPath()).isEqualTo("/");
            assertThat(cookie.getDomain()).isNull();
            assertThat(response.getHeader("Set-Cookie")).contains("SameSite=Lax");
        } else {
            cookie = cookies[0];
        }
        assertThat(response.getContentAsString()).doesNotContain(cookie.getValue());
        return new Guest(id, cookie, profile.path("nickname").asText());
    }

    String bearer() {
        var member = members.findByProviderAndProviderId("github", "on-local-1").orElseThrow();
        return "Bearer " + jwt.createAccessToken(member.getUsername(), member.getNickname(), member.getProvider());
    }

    @Test
    void actualHttpCookieAndSockJsShareTheSameIdentity() throws Exception {
        String base = "http://127.0.0.1:" + port;
        try (var client = HttpClient.newHttpClient()) {
            var session = HttpRequest.newBuilder(URI.create(base + "/guest/session"))
                    .header("X-ON-Guest", "1").POST(HttpRequest.BodyPublishers.noBody()).build();
            var issued = client.send(session, HttpResponse.BodyHandlers.ofString());
            assertThat(issued.statusCode()).isEqualTo(200);
            var profile = json.readTree(issued.body()).path("data");
            UUID id = UUID.fromString(profile.path("guestId").asText());
            guestIds.add(id);
            String cookie = issued.headers().firstValue("set-cookie").orElseThrow().split(";")[0];
            var request = HttpRequest.newBuilder(URI.create(base + "/room?page=1&size=6"))
                    .header("Cookie", cookie).GET().build();
            var list = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(list.statusCode()).isEqualTo(200);
            UUID room = UUID.fromString(json.readTree(list.body()).at("/data/rooms/0/roomId").asText());
            var guest = new Guest(id, new Cookie("on_session", cookie.split("=", 2)[1]), profile.path("nickname").asText());
            var socket = connect(guest, null);
            var response = join(socket, room, listen(socket, "/user/queue/join"));
            assertThat(response.path("userId").asText()).isEqualTo(id.toString());
            assertThat(response.path("nickName").asText()).isEqualTo(guest.nickname());
            assertThat(response.path("message").asText()).isEqualTo("OK");
        }
    }

    @Test
    void guestCookieRestoresOnlyTheStudyRoomAndCannotCreateOrUseMemberApis() throws Exception {
        mvc.perform(options("/guest/session").header("Origin", ORIGIN)
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "X-ON-Guest"))
                .andExpect(status().isOk()).andExpect(header().string("Access-Control-Allow-Credentials", "true"));
        mvc.perform(post("/guest/session")).andExpect(status().isForbidden());
        mvc.perform(post("/guest/session").header("Origin", "https://untrusted.invalid").header("X-ON-Guest", "1"))
                .andExpect(status().isForbidden());
        var guest = issue();
        assertThat(issue(guest.cookie()).id()).isEqualTo(guest.id());
        assertThat(issue(new Cookie("on_session", "invalid")).id()).isNotEqualTo(guest.id());
        assertThat(issue().id()).isNotEqualTo(guest.id());
        create("other-" + UUID.randomUUID(), false, 2);
        mvc.perform(get("/room?page=1&size=6").cookie(guest.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.rooms.length()").value(1))
                .andExpect(jsonPath("$.data.rooms[0].roomId").value(study.getId().toString()))
                .andExpect(jsonPath("$.data.rooms[0].roomName").value("열린 자습실"))
                .andExpect(jsonPath("$.data.rooms[0].roomMaximumPersonCnt").value(12));
        mvc.perform(post("/room").cookie(guest.cookie()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/member/me").cookie(guest.cookie())).andExpect(status().isUnauthorized());
        mvc.perform(get("/room").cookie(guest.cookie()).header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        db.update("update guest_sessions set expires_at = now() - interval '1 minute' where id = ?", guest.id());
        mvc.perform(get("/room").cookie(guest.cookie())).andExpect(status().isUnauthorized());
        assertThat(issue(guest.cookie()).id()).isNotEqualTo(guest.id());
    }

    String body(String name, boolean hidden, int max) throws Exception {
        return json.writeValueAsString(Map.of("name", name, "maxParticipants", max, "roomTime", 1,
                "roomType", 1, "creatorNickname", "ignored", "isPrivate", hidden, "password", "local-only"));
    }

    UUID create(String name, boolean hidden, int max) throws Exception {
        var result = mvc.perform(post("/room").header("Authorization", bearer())
                        .contentType(MediaType.APPLICATION_JSON).content(body(name, hidden, max)))
                .andExpect(status().isOk()).andReturn().getResponse();
        UUID id = UUID.fromString(json.readTree(result.getContentAsByteArray()).at("/data/roomId").asText());
        roomIds.add(id);
        return id;
    }

    @Test
    void invalidPrivateRoomDoesNotReserveItsName() throws Exception {
        String name = "validation-" + UUID.randomUUID();
        String request = body(name, true, 2).replace("local-only", "");
        mvc.perform(post("/room").header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                        .content(request)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("ROOM_002"));
        assertThat(redis.hasKey(KeyFactory.roomName(name))).isFalse();
        assertThat(rooms.existsById(create(name, false, 2))).isTrue();
    }

    @Test
    void memberCreatesOneCanonicalRoomAndAConflictCannotRemoveIt() throws Exception {
        String name = "test-" + UUID.randomUUID();
        UUID id = create(name, false, 2);
        var room = rooms.findById(id).orElseThrow();
        assertThat(room.getName()).isEqualTo(name);
        assertThat(redis.opsForValue().get(KeyFactory.roomName(name))).isEqualTo(id.toString());
        assertThat(redis.opsForHash().get(KeyFactory.roomMeta(id), "roomName")).isEqualTo(name);
        assertThat(redis.opsForSet().isMember(KeyFactory.roomActive(), id.toString())).isTrue();
        assertThat(redis.opsForZSet().score(KeyFactory.roomHot(), id.toString())).isNotNull();
        assertThat(redis.opsForZSet().score(KeyFactory.roomPublic(), id.toString())).isNotNull();
        assertThat(redis.getExpire(KeyFactory.roomNotify(id))).isPositive();
        mvc.perform(post("/room").header("Authorization", bearer()).contentType(MediaType.APPLICATION_JSON)
                .content(body(" " + name.toUpperCase(Locale.ROOT), false, 2))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ROOM_001"));
        mvc.perform(get("/room").header("Authorization", bearer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rooms[0].roomId").value(id.toString()));
        var member = connect(null, bearer());
        var queue = listen(member, "/user/queue/join");
        assertThat(join(member, id, queue).path("message").asText()).isEqualTo("OK");
        var moves = listen(member, "/user/queue/move-ack");
        var positions = listen(member, "/user/queue/pos-snapshot");
        var chat = listen(member, "/topic/room/" + id + "/chat");
        String destination = "/app/room/" + id;
        member.send(destination + "/move", Map.of("nickname", "로컬감자", "x", 10, "y", 20, "seq", 1,
                "direction", "down", "avatar", 1, "isMoving", true));
        assertThat(receive(moves).path("ok").asBoolean()).isTrue();
        member.send(destination + "/sync", Map.of());
        assertThat(receive(positions).at("/positions/0/x").asDouble()).isEqualTo(10);
        member.send(destination + "/chat", Map.of("nickname", "로컬감자", "content", "안녕하세요", "timestamp", 1));
        assertThat(receive(chat).path("content").asText()).isEqualTo("안녕하세요");
        store.publish(room);
        assertThat(redis.opsForHash().get(KeyFactory.roomMeta(id), "roomCurrentPersonCnt")).isEqualTo("1");
        member.send("/app/room/" + id + "/leave", Map.of());
        await().until(() -> "0".equals(redis.opsForHash().get(KeyFactory.roomMeta(id), "roomCurrentPersonCnt")));
    }

    @Test
    void actualSockJsJoinIsSessionScopedAndLateDisconnectPreservesReplacement() throws Exception {
        var guest = issue();
        var other = issue();
        UUID room = study.getId();
        UUID forbidden = create("other-" + UUID.randomUUID(), false, 2);
        String topic = "/topic/room/" + room + "/msg";
        var first = connect(guest, null);
        var firstQueue = listen(first, "/user/queue/join");
        var tooEarly = listen(first, topic);
        first.send("/app/room/" + forbidden + "/ping", Map.of());
        assertThat(join(first, forbidden, firstQueue).path("message").asText()).isEqualTo("CLOSED_OR_NOT_FOUND");
        assertThat(redis.opsForZSet().score(KeyFactory.roomSeen(forbidden), guest.id().toString())).isNull();
        var accepted = join(first, room, firstQueue);
        assertThat(accepted.path("message").asText()).isEqualTo("OK");
        assertThat(accepted.path("userId").asText()).isEqualTo(guest.id().toString());
        assertThat(accepted.path("nickName").asText()).isEqualTo(guest.nickname());
        assertThat(accepted.path("roomId").asText()).isEqualTo(room.toString());
        join(first, room, firstQueue);
        assertThat(tooEarly.poll(150, TimeUnit.MILLISECONDS)).isNull();
        var oldTopic = listen(first, topic);
        var replacement = connect(guest, null);
        var newQueue = listen(replacement, "/user/queue/join");
        var restored = join(replacement, room, newQueue);
        study.run(null); // Simulate a repeated local seed while the room is occupied.
        assertThat(restored.path("message").asText()).isEqualTo("ALREADY");
        assertThat(restored.path("count")).isEqualTo(accepted.path("count"));
        assertThat(firstQueue.poll(150, TimeUnit.MILLISECONDS)).isNull();
        assertThat(tooEarly).isEmpty();
        assertThat(oldTopic).isEmpty();
        await().until(() -> !first.isConnected());
        var approved = listen(replacement, topic);
        replacement.send("/app/room/" + room + "/ping", Map.of());
        var second = connect(other, null);
        var secondQueue = listen(second, "/user/queue/join");
        assertThat(join(second, room, secondQueue).path("count").asInt()).isEqualTo(accepted.path("count").asInt() + 1);
        assertThat(receive(approved).path("userId").asText()).isEqualTo(other.id().toString());
        replacement.send("/app/room/" + room + "/leave", Map.of());
        await().until(() -> !redis.opsForSet().isMember(KeyFactory.roomMembers(room), guest.id().toString()));
        join(second, room, secondQueue);
        assertThat(approved.poll(150, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void failedMoveDoesNotLeaveTheOldRoomOrLeakItsData() throws Exception {
        UUID room = create("active-" + UUID.randomUUID(), false, 2);
        UUID full = create("full-" + UUID.randomUUID(), false, 1);
        UUID occupant = UUID.randomUUID();
        try {
            joins.join(full, occupant, "테스트", "full", 120, 360, System.currentTimeMillis(), false);
            var socket = connect(null, bearer());
            var queue = listen(socket, "/user/queue/join");
            var positions = listen(socket, "/user/queue/pos-snapshot");
            var first = join(socket, room, queue);
            UUID member = UUID.fromString(first.path("userId").asText());
            assertThat(join(socket, full, queue).path("message").asText()).isEqualTo("FULL");
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(member))).isEqualTo(room.toString());
            socket.send("/app/room/" + full + "/sync", Map.of());
            assertThat(positions.poll(150, TimeUnit.MILLISECONDS)).isNull();
            socket.send("/app/room/" + room + "/sync", Map.of());
            assertThat(receive(positions).path("positions").isArray()).isTrue();
            socket.disconnect();
            await().until(() -> !redis.hasKey(KeyFactory.roomMembers(room)));
        } finally {
            redis.delete(List.of(KeyFactory.userRoom(occupant), KeyFactory.presence(full, occupant, "full")));
        }
    }

    @Test
    void expiredGuestSocketClosesAndAFreshGuestCanEnter() throws Exception {
        Guest old = issue();
        db.update("update guest_sessions set expires_at = now() + interval '2 seconds' where id = ?", old.id());
        var socket = connect(old, null);
        var queue = listen(socket, "/user/queue/join");
        UUID room = study.getId();
        assertThat(join(socket, room, queue).path("message").asText()).isEqualTo("OK");
        await().atMost(6, TimeUnit.SECONDS).until(() -> !socket.isConnected());
        await().until(() -> !redis.opsForSet().isMember(KeyFactory.roomMembers(room), old.id().toString()));
        mvc.perform(get("/room").cookie(old.cookie())).andExpect(status().isUnauthorized());
        assertThatThrownBy(() -> connect(old, null)).isInstanceOf(ExecutionException.class);
        Guest fresh = issue(old.cookie());
        assertThat(fresh.id()).isNotEqualTo(old.id());
        var next = connect(fresh, null);
        var result = join(next, room, listen(next, "/user/queue/join"));
        assertThat(result.path("userId").asText()).isEqualTo(fresh.id().toString());
        assertThat(result.path("message").asText()).isEqualTo("OK");
    }

    @Test
    void memberCredentialsWinOverGuestCookieAndPrivateRoomChecksUseTheSavedId() throws Exception {
        UUID id = create("private-" + UUID.randomUUID(), true, 3);
        assertThat(rooms.findById(id).orElseThrow().isPrivate()).isTrue();
        assertThat(redis.opsForZSet().score(KeyFactory.roomPublic(), id.toString())).isNull();
        Guest guest = issue();
        assertThatThrownBy(() -> connect(guest, "Bearer invalid")).isInstanceOf(ExecutionException.class);
        var socket = connect(guest, bearer());
        var queue = listen(socket, "/user/queue/join");
        assertThat(join(socket, id, queue).path("message").asText()).isEqualTo("CLOSED_OR_NOT_FOUND");
        socket.send("/app/room/" + id + "/join", Map.of("password", "local-only"));
        var response = receive(queue);
        assertThat(response.path("message").asText()).isEqualTo("OK");
        assertThat(response.path("nickName").asText()).isEqualTo("로컬감자");
        assertThat(response.path("userId").asText()).isNotEqualTo(guest.id().toString());
        socket.disconnect();
        await().until(() -> !redis.hasKey(KeyFactory.roomMembers(id)));
    }

    @Test
    void concurrentLastPlaceAndLateCleanupAreAtomic() throws Exception {
        UUID room = create("last-" + UUID.randomUUID(), false, 1);
        UUID one = UUID.randomUUID(), two = UUID.randomUUID();
        var barrier = new CyclicBarrier(2);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<JoinResult>> attempts = new ArrayList<>();
            for (UUID id : List.of(one, two)) {
                attempts.add(executor.submit(() -> {
                    barrier.await(2, TimeUnit.SECONDS);
                    return joins.join(room, id, "테스트", "original", 120, 360, System.currentTimeMillis(), false);
                }));
            }
            JoinResult a = attempts.getFirst().get(3, TimeUnit.SECONDS);
            JoinResult b = attempts.getLast().get(3, TimeUnit.SECONDS);
            assertThat(List.of(a.status(), b.status())).containsExactlyInAnyOrder(
                    JoinResult.JoinStatus.OK, JoinResult.JoinStatus.FULL);
            UUID winner = a.status() == JoinResult.JoinStatus.OK ? one : two;
            var retry = joins.join(room, winner, "테스트", "replacement", 120, 360, System.currentTimeMillis(), false);
            assertThat(retry.status()).isEqualTo(JoinResult.JoinStatus.ALREADY);
            assertThat(retry.count()).isEqualTo(1);
            assertThat(cleanup.removeUser(room, winner.toString(), "original", 0)).isZero();
            assertThat(cleanup.removeUser(room, winner.toString(), "", System.currentTimeMillis() - 120000)).isZero();
            assertThat(redis.opsForSet().size(KeyFactory.roomMembers(room))).isEqualTo(1L);
            assertThat(cleanup.removeUser(room, winner.toString(), "replacement", 0)).isOne();
            redis.opsForHash().put(KeyFactory.roomMeta(room), "active", "false");
            assertThat(joins.join(room, winner, "테스트", "late", 120, 360, System.currentTimeMillis(), false)
                    .status()).isEqualTo(JoinResult.JoinStatus.CLOSED_OR_NOT_FOUND);
        } finally {
            for (UUID id : List.of(one, two)) {
                redis.delete(List.of(KeyFactory.userRoom(id), KeyFactory.presence(room, id, "original"),
                        KeyFactory.presence(room, id, "replacement")));
            }
        }
    }

    @Test
    void reservationRollbackOrPublicationFailureLeavesOnlyTheSuccessfulRetry() throws Exception {
        String name = "retry-" + UUID.randomUUID();
        UUID untouched = create("keep-" + UUID.randomUUID(), false, 2);
        var failed = new AtomicReference<UUID>();
        // Fail after the actual reservation, then after the full Redis script has run.
        org.mockito.stubbing.Answer<Void> failAfterWrite = invocation -> {
            Room room = invocation.getArgument(0);
            failed.set(room.getId());
            invocation.callRealMethod();
            throw new DataAccessResourceFailureException("simulated storage failure");
        };
        doAnswer(failAfterWrite).doCallRealMethod().when(store).reserveName(any());
        doAnswer(failAfterWrite).doCallRealMethod().when(store).publish(any());
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/room").header("Authorization", bearer())
                            .contentType(MediaType.APPLICATION_JSON).content(body(name, false, 2)))
                    .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.error.code").value("ROOM_003"));
            UUID id = failed.getAndSet(null);
            assertThat(id).isNotNull();
            assertThat(rooms.existsById(id)).isFalse();
            assertThat(redis.hasKey(KeyFactory.roomName(name))).isFalse();
            assertThat(redis.hasKey(KeyFactory.roomMeta(id))).isFalse();
            assertThat(redis.hasKey(KeyFactory.roomNotify(id))).isFalse();
            assertThat(redis.opsForSet().isMember(KeyFactory.roomActive(), id.toString())).isFalse();
            assertThat(redis.opsForZSet().score(KeyFactory.roomPublic(), id.toString())).isNull();
            assertThat(redis.opsForZSet().score(KeyFactory.roomHot(), id.toString())).isNull();
        }
        UUID retry = create(name, false, 2);
        assertThat(db.queryForList("select id from rooms where name = ?", UUID.class, name)).containsExactly(retry);
        assertThat(redis.opsForValue().get(KeyFactory.roomName(name))).isEqualTo(retry.toString());
        assertThat(redis.hasKey(KeyFactory.roomMeta(untouched))).isTrue();
        assertThat(rooms.existsById(untouched)).isTrue();
    }

    StompSession connect(Guest guest, String bearer) throws Exception {
        var sockJs = new SockJsClient(List.of(new WebSocketTransport(new StandardWebSocketClient())));
        sockJs.setHttpHeaderNames("Cookie", "Origin");
        var client = new WebSocketStompClient(sockJs);
        client.setMessageConverter(new MappingJackson2MessageConverter());
        clients.add(client);
        var headers = new WebSocketHttpHeaders();
        headers.setOrigin(ORIGIN);
        if (guest != null) headers.add("Cookie", "on_session=" + guest.cookie().getValue());
        var connect = new StompHeaders();
        if (bearer != null) connect.add("Authorization", bearer);
        var connected = new CompletableFuture<StompSession>();
        client.connectAsync("ws://127.0.0.1:" + port + "/ws", headers, connect, new StompSessionHandlerAdapter() {
            @Override
            public void afterConnected(StompSession session, StompHeaders response) {
                connected.complete(session);
            }

            @Override
            public void handleTransportError(StompSession session, Throwable error) {
                connected.completeExceptionally(error);
            }
        }).whenComplete((session, error) -> {
            if (error != null) connected.completeExceptionally(error);
        });
        var socket = connected.get(5, TimeUnit.SECONDS);
        sockets.add(socket);
        return socket;
    }

    BlockingQueue<JsonNode> listen(StompSession session, String destination) {
        var queue = new LinkedBlockingQueue<JsonNode>();
        session.subscribe(destination, new StompFrameHandler() {
            public Type getPayloadType(StompHeaders headers) { return JsonNode.class; }
            public void handleFrame(StompHeaders headers, Object payload) { queue.add((JsonNode) payload); }
        });
        return queue;
    }

    JsonNode join(StompSession session, UUID room, BlockingQueue<JsonNode> queue) throws Exception {
        session.send("/app/room/" + room + "/join", json.createObjectNode());
        return receive(queue);
    }

    JsonNode receive(BlockingQueue<JsonNode> queue) throws Exception {
        JsonNode message = queue.poll(4, TimeUnit.SECONDS);
        assertThat(message).as("STOMP response").isNotNull();
        return message;
    }
}
