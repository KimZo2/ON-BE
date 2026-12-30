package com.KimZo2.Back;

import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.global.entity.Room;
import com.KimZo2.Back.global.util.KeyFactory;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;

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

@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
class LocalGuestRoomTest extends LocalRoomFixture {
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
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.rooms.length()").value(3))
                .andExpect(jsonPath("$.data.rooms[0].roomId").value(study.ids().getFirst().toString()))
                .andExpect(jsonPath("$.data.rooms[0].roomName").value("열린 자습실"))
                .andExpect(jsonPath("$.data.rooms[0].roomMaximumPersonCnt").value(40));
        mvc.perform(post("/room").cookie(guest.cookie()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/member/me").cookie(guest.cookie())).andExpect(status().isUnauthorized());
        mvc.perform(get("/room").cookie(guest.cookie()).header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        db.update("update guest_sessions set expires_at = now() - interval '1 minute' where player_id = ?", guest.id());
        mvc.perform(get("/room").cookie(guest.cookie())).andExpect(status().isUnauthorized());
        assertThat(issue(guest.cookie()).id()).isNotEqualTo(guest.id());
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
        UUID room = study.ids().getFirst();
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
            joins.join(full, actor(occupant), "full", System.currentTimeMillis());
            var socket = connect(null, bearer());
            var queue = listen(socket, "/user/queue/join");
            var first = join(socket, room, queue);
            var positions = listen(socket, "/user/queue/pos-snapshot");
            UUID member = UUID.fromString(first.path("userId").asText());
            assertThat(join(socket, full, queue).path("message").asText()).isEqualTo("FULL");
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(member))).isEqualTo(room.toString());
            socket.send("/app/room/" + full + "/sync", Map.of());
            assertThat(positions.poll(150, TimeUnit.MILLISECONDS)).isNull();
            socket.send("/app/room/" + room + "/sync", Map.of());
            assertThat(receive(positions).path("positions").isArray()).isTrue();
            socket.send("/app/room/" + room + "/leave", Map.of());
            await().until(() -> !redis.hasKey(KeyFactory.roomMembers(room)));
        } finally {
            redis.delete(List.of(KeyFactory.userRoom(occupant), KeyFactory.presence(full, occupant, "full")));
        }
    }

    @Test
    void expiredGuestSocketClosesAndAFreshGuestCanEnter() throws Exception {
        Guest old = issue();
        db.update("update guest_sessions set expires_at = now() + interval '2 seconds' where player_id = ?", old.id());
        var socket = connect(old, null);
        var queue = listen(socket, "/user/queue/join");
        UUID room = study.ids().getFirst();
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
        socket.send("/app/room/" + id + "/leave", Map.of());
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
                    return joins.join(room, actor(id), "original", System.currentTimeMillis());
                }));
            }
            JoinResult a = attempts.getFirst().get(3, TimeUnit.SECONDS);
            JoinResult b = attempts.getLast().get(3, TimeUnit.SECONDS);
            assertThat(List.of(a.status(), b.status())).containsExactlyInAnyOrder(
                    JoinResult.JoinStatus.OK, JoinResult.JoinStatus.FULL);
            UUID winner = a.status() == JoinResult.JoinStatus.OK ? one : two;
            var retry = joins.join(room, actor(winner), "replacement", System.currentTimeMillis());
            assertThat(retry.status()).isEqualTo(JoinResult.JoinStatus.ALREADY);
            assertThat(retry.count()).isEqualTo(1);
            assertThat(joins.leave(room, actor(winner), "original", System.currentTimeMillis()).departures()).isEmpty();
            assertThat(joins.sweep(room, System.currentTimeMillis()).departures()).isEmpty();
            assertThat(redis.opsForSet().size(KeyFactory.roomMembers(room))).isEqualTo(1L);
            assertThat(joins.leave(room, actor(winner), "replacement", System.currentTimeMillis()).departures()).hasSize(1);
            redis.opsForHash().put(KeyFactory.roomMeta(room), "active", "false");
            assertThat(joins.join(room, actor(winner), "late", System.currentTimeMillis())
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
}
