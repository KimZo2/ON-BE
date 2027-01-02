package com.KimZo2.Back;

import com.KimZo2.Back.domain.guest.GuestRoom;
import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.roomlogic.dto.LogicCode;
import com.KimZo2.Back.domain.roomlogic.dto.MoveCommand;
import com.KimZo2.Back.domain.roomlogic.repository.PresenceRepository;
import com.KimZo2.Back.domain.roomlogic.service.LogicService;
import com.KimZo2.Back.domain.roomparticipation.RoomConnections;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static com.KimZo2.Back.domain.room.dto.JoinResult.JoinStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
class LocalSchoolRoomTest extends LocalRoomFixture {
    @Autowired RoomConnections connections;
    @Autowired PresenceRepository presence;

    private JsonNode position(JsonNode payload, String array, UUID user) {
        for (var item : payload.path(array)) {
            if (user.toString().equals(item.path("userId").asText())) return item;
        }
        throw new AssertionError("Position missing in " + array);
    }

    private JsonNode sync(StompSession socket, UUID room, BlockingQueue<JsonNode> snapshots) throws Exception {
        socket.send("/app/room/" + room + "/sync", Map.of());
        var snapshot = receive(snapshots);
        assertThat(snapshot.path("roomId").asText()).isEqualTo(room.toString());
        assertThat(snapshot.path("serverTs").asLong()).isPositive();
        return snapshot;
    }

    private Map<String, Object> move(long seq, int x, boolean moving, boolean jumping) {
        return Map.of("seq", seq, "x", x, "y", 510, "direction", "left", "isMoving", moving,
                "jumping", jumping, "nickname", "spoof", "avatar", 99, "userId", UUID.randomUUID().toString());
    }

    private JsonNode stored(UUID room, UUID user) throws Exception {
        return json.readTree((String) redis.opsForHash().get(KeyFactory.roomPos(room), user.toString()));
    }

    @Test
    void standingGuestsMoveThroughDoorAndResumeOnlyTheLastAcceptedPosition() throws Exception {
        var room = study.ids().getFirst();
        var other = study.ids().getLast();
        String topic = "/topic/room/" + room;
        String app = "/app/room/" + room;
        var guest = issue();
        var viewer = issue();
        var observer = connect(viewer, null);
        join(observer, room, listen(observer, "/user/queue/join"));
        var updates = listen(observer, topic + "/pos");
        var departures = listen(observer, topic + "/leave");
        var observerSync = listen(observer, "/user/queue/pos-snapshot");
        sync(observer, room, observerSync);
        var observerAcks = listen(observer, "/user/queue/move-ack");
        observer.send(app + "/move", Map.of("x", 2200, "y", 620, "seq", 1, "direction", "down", "isMoving", false, "jumping", false));
        assertThat(receive(observerAcks).path("ok").asBoolean()).isTrue();
        receive(updates);
        var first = connect(guest, null);
        join(first, room, listen(first, "/user/queue/join"));
        var initial = position(receive(updates), "updates", guest.id());
        assertThat(initial.path("x").asInt()).isEqualTo(2200);
        assertThat(initial.path("y").asInt()).isEqualTo(536);
        assertThat(initial.path("direction").asText()).isEqualTo("down");
        assertThat(initial.path("seq").asLong()).isZero();
        assertThat(initial.path("isMoving").asBoolean()).isFalse();
        var acks = listen(first, "/user/queue/move-ack");
        var snapshots = listen(first, "/user/queue/pos-snapshot");
        var standing = sync(first, room, snapshots);
        assertThat(position(standing, "positions", guest.id())).isEqualTo(initial);
        assertThat(position(standing, "positions", viewer.id()).path("nickname").asText()).isEqualTo(viewer.nickname());

        first.send("/app/room/" + other + "/sync", Map.of());
        first.send("/app/room/" + other + "/move", move(60, 1250, true, false));
        assertThat(snapshots.poll(100, TimeUnit.MILLISECONDS)).isNull();
        assertThat(acks).isEmpty();
        assertThat(redis.opsForHash().hasKey(KeyFactory.roomPos(other), guest.id().toString())).isFalse();
        first.send(app + "/move", move(60, 3121, true, false));
        assertThat(receive(acks).path("code").asText()).isEqualTo("OUT_OF_BOUNDS");
        first.send(app + "/move", move(61, 1260, true, true));
        var ack = receive(acks);
        assertThat(ack.path("ok").asBoolean()).isTrue();
        var jump = position(receive(updates), "updates", guest.id());
        assertThat(jump.path("nickname").asText()).isEqualTo(guest.nickname());
        assertThat(jump.path("avatar").asInt()).isEqualTo(1);
        assertThat(jump.path("jumping").asBoolean()).isTrue();
        assertThat(jump.path("isMoving").asBoolean()).isTrue();
        assertThat(jump.path("version")).isEqualTo(ack.path("version"));
        first.send(app + "/move", move(62, 1130, false, false));
        assertThat(receive(acks).path("appliedSeq").asLong()).isEqualTo(62);
        var stop = position(receive(updates), "updates", guest.id());
        assertThat(stop.path("isMoving").asBoolean()).isFalse();
        assertThat(stop.path("jumping").asBoolean()).isFalse();
        assertThat(stop.path("x").asInt()).isEqualTo(1130);
        assertThat(stop.path("version").asLong()).isGreaterThan(jump.path("version").asLong());

        first.disconnect();
        await().until(() -> !redis.opsForHash().hasKey(KeyFactory.roomSessions(room), guest.id().toString()));
        var gracePos = position(receive(updates), "updates", guest.id());
        assertThat(gracePos.path("grace").asBoolean()).isTrue();
        assertThat(departures).isEmpty();
        var next = connect(guest, null);
        assertThat(join(next, room, listen(next, "/user/queue/join")).path("message").asText()).isEqualTo("ALREADY");
        var restored = position(receive(updates), "updates", guest.id());
        assertThat(restored.path("grace").asBoolean()).isFalse();
        assertThat(restored.path("version").asLong()).isGreaterThan(stop.path("version").asLong());
        assertThat(restored.path("seq").asLong()).isEqualTo(62);
        assertThat(restored.path("x").asInt()).isEqualTo(1130);
        var nextSync = listen(next, "/user/queue/pos-snapshot");
        assertThat(position(sync(next, room, nextSync), "positions", guest.id())).isEqualTo(restored);
        var nextAck = listen(next, "/user/queue/move-ack");
        next.send(app + "/move", move(1, 1400, true, false));
        var stale = receive(nextAck);
        assertThat(stale.path("code").asText()).isEqualTo("STALE");
        assertThat(stale.path("appliedSeq").asLong()).isEqualTo(62);
        assertThat(updates.poll(120, TimeUnit.MILLISECONDS)).isNull();
        next.send(app + "/move", move(63, 1131, true, false));
        var accepted = receive(nextAck);
        var latest = position(receive(updates), "updates", guest.id());
        assertThat(accepted.path("version")).isEqualTo(latest.path("version"));
        assertThat(latest.path("seq").asLong()).isEqualTo(63);
        assertThat(stored(room, guest.id()).path("version")).isEqualTo(latest.path("version"));
        assertThat(position(sync(observer, room, observerSync), "positions", guest.id())).isEqualTo(latest);
        var newcomer = connect(issue(), null);
        join(newcomer, room, listen(newcomer, "/user/queue/join"));
        var current = sync(newcomer, room, listen(newcomer, "/user/queue/pos-snapshot"));
        assertThat(position(current, "positions", guest.id())).isEqualTo(latest);
        next.send(app + "/leave", Map.of());
        var left = receive(departures);
        assertThat(left.path("userId").asText()).isEqualTo(guest.id().toString());
        assertThat(left.path("version").asLong()).isGreaterThan(latest.path("version").asLong());
        assertThat(redis.opsForHash().hasKey(KeyFactory.roomPos(room), guest.id().toString())).isFalse();
    }

    @Test
    void memberMapIsIsolatedAndNewTabInheritsSequenceWithoutReplayingPendingMovement() throws Exception {
        var room = create("member-" + UUID.randomUUID(), false, 4);
        var first = connect(null, bearer());
        var joinQueue = listen(first, "/user/queue/join");
        for (var school : study.ids()) {
            assertThat(redis.opsForZSet().score(KeyFactory.roomPublic(), school.toString())).isNull();
            assertThat(join(first, school, joinQueue).path("message").asText()).isEqualTo("CLOSED_OR_NOT_FOUND");
        }
        UUID user = UUID.fromString(join(first, room, joinQueue).path("userId").asText());
        var snapshots = listen(first, "/user/queue/pos-snapshot");
        assertThat(sync(first, room, snapshots).path("positions").isEmpty()).isTrue();
        var oldSession = (String) redis.opsForHash().get(KeyFactory.roomSessions(room), user.toString());
        var acks = listen(first, "/user/queue/move-ack");
        String app = "/app/room/" + room;
        first.send(app + "/move", move(62, 400, true, false));
        var original = receive(acks);
        assertThat(original.path("ok").asBoolean()).isTrue();
        var next = connect(null, bearer());
        var accepted = join(next, room, listen(next, "/user/queue/join"));
        assertThat(accepted.path("message").asText()).isEqualTo("ALREADY");
        assertThat(accepted.path("count").asInt()).isEqualTo(1);
        await().until(() -> !first.isConnected());
        var restored = position(sync(next, room, listen(next, "/user/queue/pos-snapshot")), "positions", user);
        assertThat(restored.path("nickname").asText()).isEqualTo("로컬감자");
        assertThat(restored.path("x").asInt()).isEqualTo(400);
        assertThat(restored.path("seq").asLong()).isEqualTo(62);
        assertThat(restored.path("isMoving").asBoolean()).isFalse();
        assertThat(positions.current(room, Map.of(user, original.path("version").asLong()))).isEmpty();
        long now = System.currentTimeMillis();
        assertThat(positions.move(room, actor(user), oldSession,
                new MoveCommand(40d, 50d, 70L, "up", true, false), now).status()).isEqualTo(LogicCode.NOT_MEMBER);
        assertThat(joins.leave(room, actor(user), oldSession, now).departures()).isEmpty();
        assertThat(joins.disconnect(room, actor(user), oldSession, now).departures()).isEmpty();
        assertThat(positions.snapshot(room, user, oldSession)).isNull();
        var nextAcks = listen(next, "/user/queue/move-ack");
        next.send(app + "/move", move(1, 410, false, false));
        assertThat(receive(nextAcks).path("code").asText()).isEqualTo("STALE");
        next.send(app + "/move", move(63, 411, false, false));
        assertThat(receive(nextAcks).path("appliedSeq").asLong()).isEqualTo(63);
        assertThat(stored(room, user).path("x").asInt()).isEqualTo(411);
        next.send(app + "/leave", Map.of());
        await().until(() -> !redis.hasKey(KeyFactory.roomMembers(room)));
    }

    private RoomPrincipal guestActor() {
        return new RoomPrincipal(UUID.randomUUID(), "테스트", 1, true, Instant.now().plusSeconds(3600));
    }

    // Never remove runtime keys or advance the clock of a shared local study room.
    private GuestRoom temporarySchool() throws Exception {
        UUID id = create("school-" + UUID.randomUUID(), false, 40);
        store.discard(rooms.findById(id).orElseThrow());
        db.update("update rooms set room_time = 0 where id = ?", id);
        GuestRoom directory = new GuestRoom(List.of(id), rooms, store, redis);
        assertThat(directory.allows(id)).isTrue();
        return directory;
    }

    private MoveCommand step(long seq, boolean moving) {
        return new MoveCommand(500d + seq, 510d, seq, "left", moving, false);
    }

    @Test
    void disconnectGraceIsInclusiveAndSweepCannotRemoveAReplacementOrAnExplicitLeave() throws Exception {
        UUID room = temporarySchool().ids().getFirst();
        var user = guestActor();
        long start = System.currentTimeMillis();
        for (long delay : List.of(59_000L, 60_000L, 60_001L)) {
            assertThat(joins.join(room, user, "one", start).status()).isEqualTo(OK);
            var accepted = positions.move(room, user, "one", step(62, true), start);
            assertThat(accepted.status()).isEqualTo(LogicCode.OK);
            var held = joins.disconnect(room, user, "one", start);
            assertThat(held.position().isMoving()).isFalse();
            assertThat(held.position().seq()).isEqualTo(62);
            assertThat(positions.move(room, user, "one", step(63, true), start).status()).isEqualTo(LogicCode.NOT_MEMBER);
            assertThat(joins.leave(room, user, "one", start).departures()).isEmpty();
            assertThat(joins.sweep(room, start + 59_000).departures()).isEmpty();
            assertThat(redis.opsForSet().size(KeyFactory.roomMembers(room))).isEqualTo(1);
            var gate = new CyclicBarrier(2);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var timer = pool.submit(() -> {
                    gate.await(2, TimeUnit.SECONDS);
                    return joins.sweep(room, start + delay);
                });
                var reconnect = pool.submit(() -> {
                    gate.await(2, TimeUnit.SECONDS);
                    return joins.join(room, user, "two", start + delay);
                });
                var restored = reconnect.get(3, TimeUnit.SECONDS);
                int expired = timer.get(3, TimeUnit.SECONDS).departures().size() + restored.departures().size();
                assertThat(expired).isEqualTo(delay > 60_000 ? 1 : 0);
                assertThat(restored.status()).isEqualTo(delay > 60_000 ? OK : ALREADY);
                assertThat(restored.position().seq()).isEqualTo(delay > 60_000 ? 0 : 62);
                assertThat(restored.position().x()).isEqualTo(delay > 60_000 ? 2200 : 562);
                assertThat(restored.count()).isEqualTo(1);
                assertThat(joins.sweep(room, start + 60_002).departures()).isEmpty();
                assertThat(positions.snapshot(room, user.id(), "two")).containsExactly(restored.position());
                assertThat(joins.leave(room, user, "two", start + delay).departures()).hasSize(1);
                assertThat(joins.disconnect(room, user, "two", start + delay).departures()).isEmpty();
                assertThat(redis.hasKey(KeyFactory.roomPos(room))).isFalse();
                assertThat(redis.hasKey(KeyFactory.userRoom(user.id()))).isFalse();
            }
        }
        var shortLived = new RoomPrincipal(user.id(), user.nickname(), 1, true, Instant.ofEpochMilli(start + 5000));
        joins.join(room, shortLived, "short", start);
        joins.disconnect(room, shortLived, "short", start);
        assertThat(joins.sweep(room, start + 5000).departures()).hasSize(1);
    }

    @Test
    void racingExplicitLeaveNeverRemovesNewConnectionAndLastStopSurvivesRateLimit() throws Exception {
        UUID room = temporarySchool().ids().getFirst();
        var user = guestActor();
        long now = System.currentTimeMillis();
        joins.join(room, user, "one", now);
        for (int i = 1; i <= 3; i++) {
            assertThat(positions.move(room, user, "one", step(i, true), now).status()).isEqualTo(LogicCode.OK);
        }
        assertThat(positions.move(room, user, "one", step(4, true), now).status()).isEqualTo(LogicCode.RATE_LIMIT);
        assertThat(stored(room, user.id()).path("seq").asLong()).isEqualTo(3);
        assertThat(positions.move(room, user, "one", step(5, false), now).status()).isEqualTo(LogicCode.OK);
        assertThat(positions.move(room, user, "one", step(6, false), now).status()).isEqualTo(LogicCode.RATE_LIMIT);
        assertThat(positions.move(room, user, "one", step(7, true), now + 100).status()).isEqualTo(LogicCode.OK);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var leave = pool.submit(() -> {
                gate.await(2, TimeUnit.SECONDS);
                return joins.leave(room, user, "one", now + 101);
            });
            var next = pool.submit(() -> {
                gate.await(2, TimeUnit.SECONDS);
                return joins.join(room, user, "two", now + 101);
            });
            boolean reset = !leave.get(3, TimeUnit.SECONDS).departures().isEmpty();
            JoinResult joined = next.get(3, TimeUnit.SECONDS);
            assertThat(joined.status()).isEqualTo(reset ? OK : ALREADY);
            assertThat(joined.position().seq()).isEqualTo(reset ? 0 : 7);
            assertThat(joined.count()).isEqualTo(1);
            assertThat(positions.snapshot(room, user.id(), "two")).containsExactly(joined.position());
            joins.leave(room, user, "two", now + 102);
        }
    }

    @Test
    void lostRuntimeRevokesOldSubscriptionAndRecreatesOnlyTheConfiguredRoom() throws Exception {
        var directory = temporarySchool();
        UUID room = directory.ids().getFirst();
        var user = guestActor();
        String sid = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        connections.bind(sid, room, user);
        try {
            var first = joins.join(room, user, sid, now);
            assertThat(connections.authorized(sid, room)).isTrue();
            redis.delete(KeyFactory.roomMeta(room));
            assertThat(connections.authorized(sid, room)).isFalse();
            assertThat(directory.list(user.id(), 1, 6).rooms().getFirst().roomCurrentPersonCnt()).isEqualTo(1);
            var replay = joins.join(room, user, sid, now);
            assertThat(replay.position().version()).isGreaterThan(first.position().version());
            redis.delete(KeyFactory.roomMembers(room));
            assertThat(connections.authorized(sid, room)).isFalse();
            assertThat(positions.snapshot(room, user.id(), sid)).isNull();
            assertThat(directory.list(user.id(), 1, 6).rooms().getFirst().roomCurrentPersonCnt()).isZero();
            var replacement = joins.join(room, user, "next", now);
            assertThat(replacement.status()).isEqualTo(OK);
            assertThat(replacement.position().seq()).isZero();
            assertThat(connections.authorized(sid, room)).isFalse();
            redis.delete(KeyFactory.roomSessions(room));
            assertThat(joins.sweep(room, now).departures()).hasSize(1);
            assertThat(redis.hasKey(KeyFactory.roomPos(room))).isFalse();
            store.discard(rooms.findById(room).orElseThrow());
            assertThat(directory.allows(room)).isTrue();
            assertThat(directory.allows(UUID.randomUUID())).isFalse();
            assertThat(joins.join(room, user, sid, now).count()).isEqualTo(1);
            redis.delete(KeyFactory.roomPos(room));
            assertThat(connections.authorized(sid, room)).isFalse();
            assertThat(positions.move(room, user, sid, step(99, true), now).status()).isEqualTo(LogicCode.NOT_MEMBER);
            assertThat(joins.join(room, user, "fresh", now).position().seq()).isZero();
            joins.leave(room, user, "fresh", now);
        } finally {
            connections.remove(sid);
        }
    }

    @Test
    void socketWithLostMembershipMustReconnectBeforeItCanReceiveOrSend() throws Exception {
        UUID room = create("dropped-" + UUID.randomUUID(), false, 2);
        var first = connect(null, bearer());
        join(first, room, listen(first, "/user/queue/join"));
        var oldUpdates = listen(first, "/topic/room/" + room + "/pos");
        sync(first, room, listen(first, "/user/queue/pos-snapshot"));
        redis.delete(KeyFactory.roomMembers(room));
        first.send("/app/room/" + room + "/ping", Map.of());
        await().until(() -> !first.isConnected());
        var fresh = connect(null, bearer());
        assertThat(join(fresh, room, listen(fresh, "/user/queue/join")).path("message").asText()).isEqualTo("OK");
        var ack = listen(fresh, "/user/queue/move-ack");
        fresh.send("/app/room/" + room + "/move", move(1, 100, false, false));
        assertThat(receive(ack).path("ok").asBoolean()).isTrue();
        assertThat(oldUpdates).isEmpty();
        fresh.send("/app/room/" + room + "/leave", Map.of());
        await().until(() -> !redis.hasKey(KeyFactory.roomMembers(room)));
    }

    @Test
    void walkingAtTenHzWithFiveJumpsAndJitterAllowsLandingButRejectsEdgeSpam() throws Exception {
        UUID room = temporarySchool().ids().getFirst();
        var user = guestActor();
        long start = System.currentTimeMillis();
        joins.join(room, user, "walk", start);
        long seq = 0;
        for (int jump = 0; jump < 5; jump++) {
            long base = start + jump * 510L;
            for (int offset : new int[]{0, 2, 95, 203, 296, 401, 410}) {
                var frame = new MoveCommand(1400d + seq, 536d, ++seq, "right", true, offset < 410);
                assertThat(positions.move(room, user, "walk", frame, base + offset).status()).isEqualTo(LogicCode.OK);
            }
        }
        long now = start + 2550;
        boolean jumping = true;
        boolean rejected = false;
        for (int i = 0; i < 8; i++) {
            var frame = new MoveCommand(1500d, 536d, ++seq, "right", true, jumping);
            var result = positions.move(room, user, "walk", frame, now);
            if (result.status() == LogicCode.RATE_LIMIT) {
                rejected = true;
                break;
            }
            jumping = !jumping;
        }
        assertThat(rejected).isTrue();
        var stop = positions.move(room, user, "walk", step(++seq, false), now);
        assertThat(stop.status()).isEqualTo(LogicCode.OK);
        assertThat(stop.position().isMoving()).isFalse();
        assertThat(stop.position().jumping()).isFalse();
        joins.leave(room, user, "walk", now);
        assertThat(redis.hasKey(KeyFactory.roomMeta(room) + ":moveBudget")).isFalse();
    }

    @Test
    void switchingSchoolsRetiresOldSubscriptionsAndExplicitLeaveBeforeCloseHasNoGrace() throws Exception {
        UUID from = study.ids().getFirst(), to = study.ids().getLast();
        var guest = issue();
        var socket = connect(guest, null);
        var approvals = listen(socket, "/user/queue/join");
        join(socket, from, approvals);
        var oldUpdates = listen(socket, "/topic/room/" + from + "/pos");
        var snapshots = listen(socket, "/user/queue/pos-snapshot");
        sync(socket, from, snapshots);
        assertThat(join(socket, to, approvals).path("message").asText()).isEqualTo("OK");
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(from), guest.id().toString())).isFalse();
        assertThat(redis.opsForHash().hasKey(KeyFactory.roomPos(from), guest.id().toString())).isFalse();
        assertThat(redis.opsForValue().get(KeyFactory.userRoom(guest.id()))).isEqualTo(to.toString());
        var witness = connect(issue(), null);
        join(witness, from, listen(witness, "/user/queue/join"));
        socket.send("/app/room/" + from + "/sync", Map.of());
        assertThat(oldUpdates.poll(100, TimeUnit.MILLISECONDS)).isNull();
        assertThat(snapshots).isEmpty();
        assertThat(position(sync(socket, to, snapshots), "positions", guest.id()).path("seq").asLong()).isZero();
        socket.send("/app/room/" + to + "/leave", Map.of());
        socket.disconnect();
        await().until(() -> !redis.hasKey(KeyFactory.userRoom(guest.id())));
        assertThat(redis.opsForZSet().score(KeyFactory.roomMeta(to) + ":grace", guest.id().toString())).isNull();
    }

    @Test
    void memberPositionFromPreviousFormatKeepsItsSequenceAndUsesAuthenticatedProfile() throws Exception {
        UUID room = create("legacy-" + UUID.randomUUID(), false, 2);
        var user = actor(UUID.randomUUID());
        long now = System.currentTimeMillis();
        joins.join(room, user, "one", now);
        redis.opsForHash().put(KeyFactory.roomPos(room), user.getName(), "old,profile,10.5,20,999,62,right,7,true");
        var takeover = joins.join(room, user, "two", now);
        assertThat(takeover.position().nickname()).isEqualTo(user.nickname());
        assertThat(takeover.position().avatar()).isEqualTo(user.avatar());
        assertThat(takeover.position().seq()).isEqualTo(62);
        assertThat(takeover.position().x()).isEqualTo(10.5);
        assertThat(positions.move(room, user, "two", step(1, true), now).status()).isEqualTo(LogicCode.STALE);
        assertThat(positions.move(room, user, "two", step(63, true), now).status()).isEqualTo(LogicCode.OK);
        joins.leave(room, user, "two", now);
    }

    @Test
    void movingJumpLandingAndNextJumpAreAllPublishedBeforeTheSameBatchFlush() throws Exception {
        UUID room = temporarySchool().ids().getFirst();
        var user = guestActor();
        joins.join(room, user, "one", System.currentTimeMillis());
        // Use the real Redis scripts with manual flushes so no timer can split the three edges.
        var broker = mock(SimpMessagingTemplate.class);
        var logic = new LogicService(presence, positions, broker);
        var sent = new ArrayList<JsonNode>();
        doAnswer(call -> {
            JsonNode payload = json.valueToTree((Object) call.getArgument(1));
            sent.add(position(payload, "updates", user.id()));
            return null;
        }).when(broker).convertAndSend(eq("/topic/room/" + room + "/pos"), any(Object.class));
        long seq = 0;
        for (boolean jumping : List.of(true, false, true)) {
            var command = new MoveCommand(400d + seq, 536d, ++seq, "right", true, jumping);
            var ack = logic.updatePosition(room, user, "one", command);
            assertThat(ack.ok()).isTrue();
            assertThat(sent).hasSize((int) seq);
            var edge = sent.getLast();
            assertThat(edge.path("version").asLong()).isEqualTo(ack.version());
            assertThat(edge.path("jumping").asBoolean()).isEqualTo(jumping);
            assertThat(edge.path("isMoving").asBoolean()).isTrue();
        }
        var pending = new MoveCommand(404d, 536d, 4L, "right", true, true);
        assertThat(logic.updatePosition(room, user, "one", pending).ok()).isTrue();
        assertThat(sent).hasSize(3);
        var takeover = joins.join(room, user, "two", System.currentTimeMillis());
        logic.broadcast(room, takeover, "SESSION_EXPIRED");
        logic.flushBatches();
        assertThat(sent).hasSize(4);
        assertThat(sent.getLast().path("jumping").asBoolean()).isFalse();
        assertThat(sent.getLast().path("version").asLong()).isEqualTo(takeover.position().version());
        joins.leave(room, user, "two", System.currentTimeMillis());
    }
}
