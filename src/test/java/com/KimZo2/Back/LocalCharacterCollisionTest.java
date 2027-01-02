package com.KimZo2.Back;

import com.KimZo2.Back.domain.roomlogic.dto.LogicCode;
import com.KimZo2.Back.domain.roomlogic.dto.MoveCommand;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.study.StudyService;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.stomp.StompSession;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class LocalCharacterCollisionTest extends LocalRoomFixture {
    @Autowired StudyService studyService;

    private record Actor(Guest guest, StompSession session,
                         BlockingQueue<JsonNode> acks,
                         BlockingQueue<JsonNode> updates,
                         BlockingQueue<JsonNode> snapshots,
                         BlockingQueue<JsonNode> studyReplies) {}

    private Actor enter(UUID room) throws Exception {
        var guest = issue();
        var session = connect(guest, null);
        var joinQueue = listen(session, "/user/queue/join");
        var res = join(session, room, joinQueue);
        assertThat(res.path("message").asText()).isEqualTo("OK");
        return new Actor(
                guest,
                session,
                listen(session, "/user/queue/move-ack"),
                listen(session, "/topic/room/" + room + "/pos"),
                listen(session, "/user/queue/pos-snapshot"),
                listen(session, "/user/queue/study")
        );
    }

    private JsonNode move(Actor actor, UUID room, long seq, double x, double y, String dir, boolean moving, boolean jumping) throws Exception {
        actor.session().send("/app/room/" + room + "/move", Map.of(
                "x", x, "y", y, "seq", seq, "direction", dir, "isMoving", moving, "jumping", jumping));
        return receive(actor.acks());
    }

    private JsonNode stored(UUID room, UUID userId) throws Exception {
        String raw = (String) redis.opsForHash().get(KeyFactory.roomPos(room), userId.toString());
        assertThat(raw).isNotNull();
        return json.readTree(raw);
    }

    private JsonNode awaitPosUpdate(BlockingQueue<JsonNode> queue, UUID userId, boolean expectedGrace) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            JsonNode msg = queue.poll(200, TimeUnit.MILLISECONDS);
            if (msg == null) continue;
            for (JsonNode update : msg.path("updates")) {
                if (userId.toString().equals(update.path("userId").asText())
                        && update.path("grace").asBoolean() == expectedGrace) {
                    return update;
                }
            }
        }
        throw new AssertionError("Expected pos update for " + userId + " with grace=" + expectedGrace);
    }

    @Test
    void standingCollisionReturnsAuthoritativeAckWithoutConsumingBudgetAndBlocksTunneling() throws Exception {
        UUID room = study.ids().getFirst();
        var a = enter(room);
        var b = enter(room);

        // Place A at (1800, 500) and B at (1860, 500) -> dx=60 >= 36, non-overlapping (B moves from 2240 -> 1860 without crossing A).
        assertThat(move(a, room, 1, 1800, 500, "down", false, false).path("code").asText()).isEqualTo("OK");
        var bPlace = move(b, room, 1, 1860, 500, "left", false, false);
        assertThat(bPlace.path("code").asText()).isEqualTo("OK");
        long bVersion = bPlace.path("version").asLong();

        // B attempts to step into A's ellipse (dx=30 < 36) -> COLLISION with authoritative server coordinates & version.
        var collision = move(b, room, 2, 1830, 500, "left", true, false);
        assertThat(collision.path("ok").asBoolean()).isFalse();
        assertThat(collision.path("code").asText()).isEqualTo("COLLISION");
        assertThat(collision.path("appliedSeq").asLong()).isEqualTo(1);
        assertThat(collision.path("requestedSeq").asLong()).isEqualTo(2);
        assertThat(collision.path("version").asLong()).isEqualTo(bVersion);
        assertThat(collision.path("x").asDouble()).isEqualTo(1860.0);
        assertThat(collision.path("y").asDouble()).isEqualTo(500.0);

        // Authoritative Redis positions remain untouched for both A and B.
        assertThat(stored(room, a.guest().id()).path("x").asDouble()).isEqualTo(1800.0);
        assertThat(stored(room, b.guest().id()).path("x").asDouble()).isEqualTo(1860.0);

        // Repeated rapid collisions must NOT consume moveBudget (no false RATE_LIMIT).
        for (int i = 0; i < 5; i++) {
            var repeat = move(b, room, 3 + i, 1830, 500, "left", true, false);
            assertThat(repeat.path("code").asText()).isEqualTo("COLLISION");
            assertThat(repeat.path("appliedSeq").asLong()).isEqualTo(1);
            assertThat(repeat.path("requestedSeq").asLong()).isEqualTo(3 + i);
        }

        // Big-step tunneling across A from (1860, 500) to (1740, 500) is blocked!
        var tunnel = move(b, room, 8, 1740, 500, "left", true, false);
        assertThat(tunnel.path("code").asText()).isEqualTo("COLLISION");
        assertThat(tunnel.path("x").asDouble()).isEqualTo(1860.0);

        // Stationary rotation / jump-in-place at (1860, 500) is allowed immediately after collisions.
        var rotate = move(b, room, 9, 1860, 500, "up", false, true);
        assertThat(rotate.path("ok").asBoolean()).isTrue();
        assertThat(rotate.path("appliedSeq").asLong()).isEqualTo(9);

        // Tangential pass at dy = 20 (y=520) passes cleanly without colliding.
        TimeUnit.MILLISECONDS.sleep(220);
        assertThat(move(b, room, 10, 1860, 520, "down", false, false).path("code").asText()).isEqualTo("OK");
        TimeUnit.MILLISECONDS.sleep(120);
        assertThat(move(b, room, 11, 1740, 520, "left", false, false).path("code").asText()).isEqualTo("OK");
    }

    @Test
    void simultaneousHeadOnMoveSerializesAtomicallyInRedis() throws Exception {
        UUID room = study.ids().get(1);
        var a = enter(room);
        var b = enter(room);

        assertThat(move(a, room, 1, 1700, 500, "right", false, false).path("code").asText()).isEqualTo("OK");
        assertThat(move(b, room, 1, 1800, 500, "left", false, false).path("code").asText()).isEqualTo("OK");

        // Both move concurrently to shared midpoint (1750, 500) -> 50px from each start, so exactly one wins and the other collides.
        var barrier = new CyclicBarrier(2);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<JsonNode> fa = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                return move(a, room, 2, 1750, 500, "right", true, false);
            });
            Future<JsonNode> fb = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                return move(b, room, 2, 1750, 500, "left", true, false);
            });
            JsonNode ackA = fa.get(5, TimeUnit.SECONDS);
            JsonNode ackB = fb.get(5, TimeUnit.SECONDS);

            assertThat(List.of(ackA.path("code").asText(), ackB.path("code").asText()))
                    .containsExactlyInAnyOrder("OK", "COLLISION");

            // Verify final authoritative coordinates do NOT overlap.
            JsonNode posA = stored(room, a.guest().id());
            JsonNode posB = stored(room, b.guest().id());
            double dx = (posA.path("x").asDouble() - posB.path("x").asDouble()) / 36.0;
            double dy = (posA.path("y").asDouble() - posB.path("y").asDouble()) / 20.0;
            assertThat(dx * dx + dy * dy).isGreaterThanOrEqualTo(1.0 - 1e-9);
        }
    }

    @Test
    void spawnSlotsSpreadThirteenGuestsAndFallbackWithoutRejectingOrTrapping() throws Exception {
        UUID room = study.ids().getLast();
        List<Actor> actors = new ArrayList<>();
        List<double[]> coords = new ArrayList<>();

        // First 13 guests get mutually non-overlapping spawn slots.
        for (int i = 0; i < 13; i++) {
            var actor = enter(room);
            actors.add(actor);
            JsonNode pos = stored(room, actor.guest().id());
            double x = pos.path("x").asDouble();
            double y = pos.path("y").asDouble();
            for (double[] prev : coords) {
                double dx = (x - prev[0]) / 36.0;
                double dy = (y - prev[1]) / 20.0;
                assertThat(dx * dx + dy * dy).isGreaterThanOrEqualTo(1.0 - 1e-9);
            }
            coords.add(new double[]{x, y});
        }

        // 14th guest still joins OK at fallback (2200, 536) without moving existing guests.
        var fourteenth = enter(room);
        JsonNode fallbackPos = stored(room, fourteenth.guest().id());
        assertThat(fallbackPos.path("x").asDouble()).isEqualTo(2200.0);
        assertThat(fallbackPos.path("y").asDouble()).isEqualTo(536.0);
        assertThat(stored(room, actors.getFirst().guest().id()).path("x").asDouble()).isEqualTo(coords.getFirst()[0]);

        // Move bottom-center actors (9 at (2200,584) and 3 at (2200,560)) straight down out of the way,
        // so fourteenth (overlapping actor[0] at (2200,536)) has open space below to escape.
        assertThat(move(actors.get(9), room, 1, 2200, 680, "down", false, false).path("code").asText()).isEqualTo("OK");
        assertThat(move(actors.get(3), room, 1, 2200, 650, "down", false, false).path("code").asText()).isEqualTo("OK");
        var escape = move(fourteenth, room, 1, 2200, 550, "down", true, false);
        assertThat(escape.path("code").asText()).isEqualTo("OK");
    }

    @Test
    void seatedParticipantDoesNotBlockFloorAndRecoversFromRedisKeyLossAndRestart() throws Exception {
        UUID room = study.ids().getFirst();
        var sitter = enter(room);
        var walker = enter(room);

        // Sitter moves to seat 1 access point (1843.52, 284) and sits.
        assertThat(move(sitter, room, 1, 1843.52, 284, "up", false, false).path("code").asText()).isEqualTo("OK");
        String sitReq = UUID.randomUUID().toString();
        sitter.session().send("/app/room/" + room + "/study",
                Map.of("action", "SIT", "requestId", sitReq, "seatId", 1));
        assertThat(receive(sitter.studyReplies()).path("code").asText()).isEqualTo("OK");
        assertThat(redis.opsForSet().isMember(KeyFactory.roomSeated(room), sitter.guest().id().toString())).isTrue();

        // Walker can walk directly onto/through sitter's floor coordinate while sitter is seated.
        assertThat(move(walker, room, 1, 1843.52, 284, "left", false, false).path("code").asText()).isEqualTo("OK");

        // Simulate Redis :seated key eviction -> tick() reconciles and restores seated flag!
        redis.delete(KeyFactory.roomSeated(room));
        studyService.tick();
        assertThat(redis.opsForSet().isMember(KeyFactory.roomSeated(room), sitter.guest().id().toString())).isTrue();

        // Walker steps aside, sitter stands up -> :seated is removed and sitter blocks floor again.
        TimeUnit.MILLISECONDS.sleep(120);
        assertThat(move(walker, room, 2, 1780, 284, "left", false, false).path("code").asText()).isEqualTo("OK");
        String standReq = UUID.randomUUID().toString();
        sitter.session().send("/app/room/" + room + "/study",
                Map.of("action", "STAND", "requestId", standReq));
        assertThat(receive(sitter.studyReplies()).path("code").asText()).isEqualTo("OK");
        assertThat(redis.opsForSet().isMember(KeyFactory.roomSeated(room), sitter.guest().id().toString())).isFalse();

        TimeUnit.MILLISECONDS.sleep(120);
        var blocked = move(walker, room, 3, 1830, 284, "right", true, false);
        assertThat(blocked.path("code").asText()).isEqualTo("COLLISION");

        // Simulate stale :seated key left over after restart -> moving clears it atomically in move.lua.
        redis.opsForSet().add(KeyFactory.roomSeated(room), walker.guest().id().toString());
        TimeUnit.MILLISECONDS.sleep(120);
        assertThat(move(walker, room, 4, 1770, 284, "left", false, false).path("code").asText()).isEqualTo("OK");
        assertThat(redis.opsForSet().isMember(KeyFactory.roomSeated(room), walker.guest().id().toString())).isFalse();

        // Release seat 1 cleanly before test exit.
        sitter.session().send("/app/room/" + room + "/study",
                Map.of("action", "RELEASE", "requestId", UUID.randomUUID().toString()));
        assertThat(receive(sitter.studyReplies()).path("code").asText()).isEqualTo("OK");
    }

    @Test
    void graceDisconnectBroadcastsGraceTrueAllowsPassThroughAndReconnectAllowsOverlapEscape() throws Exception {
        UUID room = study.ids().get(1);
        var a = enter(room);
        var b = enter(room);

        assertThat(move(a, room, 1, 1800, 500, "down", false, false).path("code").asText()).isEqualTo("OK");
        assertThat(move(b, room, 1, 1860, 500, "left", false, false).path("code").asText()).isEqualTo("OK");

        // While A is actively connected and standing still, B is blocked.
        assertThat(move(b, room, 2, 1820, 500, "left", true, false).path("code").asText()).isEqualTo("COLLISION");

        // A disconnects (enters 60s grace) -> B receives /topic/room/{id}/pos with grace=true.
        a.session().disconnect();
        JsonNode graceUpdate = awaitPosUpdate(b.updates(), a.guest().id(), true);
        assertThat(graceUpdate.path("isMoving").asBoolean()).isFalse();
        assertThat(graceUpdate.path("jumping").asBoolean()).isFalse();

        // Snapshot also reports grace=true for A.
        b.session().send("/app/room/" + room + "/sync", Map.of());
        JsonNode snap = receive(b.snapshots());
        JsonNode aSnap = null;
        for (JsonNode p : snap.path("positions")) {
            if (a.guest().id().toString().equals(p.path("userId").asText())) aSnap = p;
        }
        assertThat(aSnap).isNotNull();
        assertThat(aSnap.path("grace").asBoolean()).isTrue();

        // While A is in grace, B can move right onto A's coordinate (1800, 500).
        TimeUnit.MILLISECONDS.sleep(120);
        assertThat(move(b, room, 3, 1800, 500, "right", false, false).path("code").asText()).isEqualTo("OK");

        // A reconnects -> ALREADY, broadcasts grace=false, and overlaps B at (1800, 500).
        var aReconnected = connect(a.guest(), null);
        var aRejoin = listen(aReconnected, "/user/queue/join");
        assertThat(join(aReconnected, room, aRejoin).path("message").asText()).isEqualTo("ALREADY");
        awaitPosUpdate(b.updates(), a.guest().id(), false);

        // Both A and B overlap at (1800, 500); A can escape farther away without being trapped.
        var aAcks = listen(aReconnected, "/user/queue/move-ack");
        aReconnected.send("/app/room/" + room + "/move",
                Map.of("x", 1820, "y", 500, "seq", 2, "direction", "right", "isMoving", true, "jumping", false));
        assertThat(receive(aAcks).path("code").asText()).isEqualTo("OK");

        // Moving back closer toward B while still overlapping (distance 20 -> 10) is blocked!
        TimeUnit.MILLISECONDS.sleep(120);
        aReconnected.send("/app/room/" + room + "/move",
                Map.of("x", 1810, "y", 500, "seq", 3, "direction", "left", "isMoving", true, "jumping", false));
        assertThat(receive(aAcks).path("code").asText()).isEqualTo("COLLISION");

        // Moving farther away to (1840, 500) completely exits overlap -> OK!
        aReconnected.send("/app/room/" + room + "/move",
                Map.of("x", 1840, "y", 500, "seq", 4, "direction", "right", "isMoving", false, "jumping", false));
        assertThat(receive(aAcks).path("code").asText()).isEqualTo("OK");
    }

    @Test
    void roomIsolationAbortSeatPreservationAndLegacyMemberNoCollision() throws Exception {
        // 1. Different guest rooms do not collide at identical coordinates.
        UUID room1 = study.ids().getFirst();
        UUID room2 = study.ids().getLast();
        var g1 = enter(room1);
        var g2 = enter(room2);
        assertThat(move(g1, room1, 1, 1800, 500, "down", false, false).path("code").asText()).isEqualTo("OK");
        assertThat(move(g2, room2, 1, 1800, 500, "down", false, false).path("code").asText()).isEqualTo("OK");

        // 2. Room switch ABORT preserves :seated state in previous room.
        studyService.tick();
        assertThat(move(g1, room1, 2, 1944, 284, "up", false, false).path("code").asText()).isEqualTo("OK");
        g1.session().send("/app/room/" + room1 + "/study",
                Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 2));
        assertThat(receive(g1.studyReplies()).path("code").asText()).isEqualTo("OK");
        assertThat(redis.opsForSet().isMember(KeyFactory.roomSeated(room1), g1.guest().id().toString())).isTrue();

        String attemptId = UUID.randomUUID().toString();
        var principal = new RoomPrincipal(g1.guest().id(), g1.guest().nickname(), 1, true, Instant.now().plusSeconds(3600));
        long now = System.currentTimeMillis();
        joins.join(room2, principal, "switch-abort-session", now, room1, false, attemptId);
        assertThat(redis.opsForSet().isMember(KeyFactory.roomSeated(room1), g1.guest().id().toString())).isFalse();
        joins.abortJoin(room2, g1.guest().id(), attemptId, now + 10);
        assertThat(redis.opsForSet().isMember(KeyFactory.roomSeated(room1), g1.guest().id().toString())).isTrue();

        // 3. Legacy member room ignores character collision.
        UUID legacyRoom = create("legacy-collision-check", false, 10);
        UUID memberA = UUID.randomUUID();
        UUID memberB = UUID.randomUUID();
        var pA = actor(memberA);
        var pB = actor(memberB);
        joins.join(legacyRoom, pA, "legacy-sA", now);
        joins.join(legacyRoom, pB, "legacy-sB", now);
        var mA = positions.move(legacyRoom, pA, "legacy-sA", new MoveCommand(500.0, 500.0, 1L, "down", false, false), now + 10);
        var mB = positions.move(legacyRoom, pB, "legacy-sB", new MoveCommand(500.0, 500.0, 1L, "down", false, false), now + 20);
        assertThat(mA.status()).isEqualTo(LogicCode.OK);
        assertThat(mB.status()).isEqualTo(LogicCode.OK);
        joins.leave(legacyRoom, pA, "legacy-sA", now + 30);
        joins.leave(legacyRoom, pB, "legacy-sB", now + 40);
    }

    @Test
    void staleSeatedMemberNotInActiveParticipantsIsPurgedByTickAndConcurrentSitStandMoveStaysConsistent() throws Exception {
        UUID room1 = study.ids().getFirst();
        UUID room2 = study.ids().getLast();
        var standingA = enter(room1);
        assertThat(move(standingA, room1, 1, 1800, 500, "down", false, false).path("code").asText()).isEqualTo("OK");
        var walkerC = enter(room1);
        assertThat(move(walkerC, room1, 1, 1860, 500, "left", false, false).path("code").asText()).isEqualTo("OK");
        var sitterB = enter(room1);
        assertThat(move(sitterB, room1, 1, 1843.52, 284, "up", false, false).path("code").asText()).isEqualTo("OK");
        var otherRoomD = enter(room2);

        // sitterB sits in room1; otherRoomD sits in room2 (room isolation check).
        sitterB.session().send("/app/room/" + room1 + "/study",
                Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        assertThat(receive(sitterB.studyReplies()).path("code").asText()).isEqualTo("OK");
        assertThat(move(otherRoomD, room2, 1, 1843.52, 284, "up", false, false).path("code").asText()).isEqualTo("OK");
        otherRoomD.session().send("/app/room/" + room2 + "/study",
                Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        assertThat(receive(otherRoomD.studyReplies()).path("code").asText()).isEqualTo("OK");

        // Inject stale :seated entry for standingA (who is NOT in active.participants!) directly into Redis.
        String seatedKey1 = KeyFactory.roomSeated(room1);
        String seatedKey2 = KeyFactory.roomSeated(room2);
        redis.opsForSet().add(seatedKey1, standingA.guest().id().toString());
        assertThat(redis.opsForSet().isMember(seatedKey1, standingA.guest().id().toString())).isTrue();

        // tick() reconciles room1: removes stale standingA while keeping sitterB in room1 and otherRoomD in room2.
        studyService.tick();
        assertThat(redis.opsForSet().isMember(seatedKey1, standingA.guest().id().toString())).isFalse();
        assertThat(redis.opsForSet().isMember(seatedKey1, sitterB.guest().id().toString())).isTrue();
        assertThat(redis.opsForSet().isMember(seatedKey2, otherRoomD.guest().id().toString())).isTrue();

        // Now walkerC moving into standingA at (1830, 500) MUST collide (no stale-seated collision bypass!).
        assertThat(move(walkerC, room1, 2, 1830, 500, "left", true, false).path("code").asText()).isEqualTo("COLLISION");

        // Concurrent SIT/STAND/RELEASE, moves, and tick() must stay deadlock-free and consistent.
        var barrier = new CyclicBarrier(3);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> fStudy = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                for (int i = 0; i < 4; i++) {
                    sitterB.session().send("/app/room/" + room1 + "/study",
                            Map.of("action", "STAND", "requestId", UUID.randomUUID().toString()));
                    assertThat(receive(sitterB.studyReplies()).path("code").asText()).isEqualTo("OK");
                    sitterB.session().send("/app/room/" + room1 + "/study",
                            Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
                    assertThat(receive(sitterB.studyReplies()).path("code").asText()).isEqualTo("OK");
                }
                sitterB.session().send("/app/room/" + room1 + "/study",
                        Map.of("action", "RELEASE", "requestId", UUID.randomUUID().toString()));
                assertThat(receive(sitterB.studyReplies()).path("code").asText()).isEqualTo("OK");
                return null;
            });
            Future<?> fMove = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                for (int i = 0; i < 4; i++) {
                    var ack = move(walkerC, room1, 10 + i, 1860 + (i % 2) * 5, 500, "right", false, false);
                    assertThat(ack.path("code").asText()).isIn("OK", "RATE_LIMIT");
                    TimeUnit.MILLISECONDS.sleep(110);
                }
                return null;
            });
            Future<?> fTick = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                for (int i = 0; i < 4; i++) {
                    studyService.tick();
                    TimeUnit.MILLISECONDS.sleep(50);
                }
                return null;
            });
            fStudy.get(10, TimeUnit.SECONDS);
            fMove.get(10, TimeUnit.SECONDS);
            fTick.get(10, TimeUnit.SECONDS);
        }

        // After sitterB released seat 1, room1 has no seated users -> tick() leaves room1 :seated empty/deleted,
        // while room2's otherRoomD remains seated.
        studyService.tick();
        assertThat(redis.hasKey(seatedKey1)).isFalse();
        assertThat(redis.opsForSet().isMember(seatedKey2, otherRoomD.guest().id().toString())).isTrue();

        otherRoomD.session().send("/app/room/" + room2 + "/study",
                Map.of("action", "RELEASE", "requestId", UUID.randomUUID().toString()));
        assertThat(receive(otherRoomD.studyReplies()).path("code").asText()).isEqualTo("OK");
    }
}
