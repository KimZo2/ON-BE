package com.KimZo2.Back;

import com.KimZo2.Back.domain.study.StudyService;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.messaging.simp.stomp.StompSession;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Import(LocalGuestLifetimeTest.TestTime.class)
class LocalStudyTest extends LocalRoomFixture {
    @Autowired LocalGuestLifetimeTest.AdjustableClock clock;
    @Autowired StudyService studies;

    record Client(Guest guest, StompSession socket, BlockingQueue<JsonNode> privateQueue) {}

    private Client enter(Guest guest, UUID room) throws Exception {
        var socket = connect(guest, null);
        assertThat(join(socket, room, listen(socket, "/user/queue/join")).path("message").asText()).isIn("OK", "ALREADY");
        var queue = listen(socket, "/user/queue/study");
        var position = listen(socket, "/user/queue/pos-snapshot");
        socket.send("/app/room/" + room + "/sync", Map.of());
        receive(position);
        var client = new Client(guest, socket, queue);
        assertThat(command(client, room, "SYNC", Map.of()).path("code").asText()).isEqualTo("OK");
        return client;
    }

    private JsonNode command(Client client, UUID room, String action, Map<String, Object> args) throws Exception {
        return command(client, room, action, UUID.randomUUID(), args);
    }

    private JsonNode command(Client client, UUID room, String action, UUID request, Map<String, Object> args) throws Exception {
        send(client, room, action, request, args);
        return reply(client, request);
    }

    private void send(Client client, UUID room, String action, UUID request, Map<String, Object> args) {
        var payload = new HashMap<>(args);
        payload.put("action", action);
        payload.put("requestId", request.toString());
        client.socket().send("/app/room/" + room + "/study", payload);
    }

    private JsonNode reply(Client client, UUID request) throws Exception {
        for (;;) {
            var message = receive(client.privateQueue());
            if (message.path("requestId").asText().equals(request.toString())) return message;
        }
    }

    private void move(Client client, UUID room) throws Exception {
        move(client, room, 1843.52, 284);
    }

    private void move(Client client, UUID room, double x, double y) throws Exception {
        var queue = listen(client.socket(), "/user/queue/move-ack");
        client.socket().send("/app/room/" + room + "/move",
                Map.of("x", x, "y", y, "seq", 1, "direction", "up", "isMoving", false));
        assertThat(receive(queue).path("code").asText()).isEqualTo("OK");
    }

    @Test
    void exclusiveSeatPrivacyRestAndReconnectUseServerState() throws Exception {
        Instant start = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        clock.time = start;
        UUID room = study.ids().getFirst(), other = study.ids().getLast();
        var a = enter(issue(), room);
        var b = enter(issue(), room);
        assertThat(command(a, room, "SIT", Map.of("seatId", 1)).path("code").asText()).isEqualTo("TOO_FAR");
        send(a, other, "SYNC", UUID.randomUUID(), Map.of());
        assertThat(a.privateQueue().poll(150, TimeUnit.MILLISECONDS)).isNull();
        move(a, room);
        move(b, room, 1843.52 + 40, 284);
        UUID ra = UUID.randomUUID(), rb = UUID.randomUUID();
        send(a, room, "SIT", ra, Map.of("seatId", 1));
        send(b, room, "SIT", rb, Map.of("seatId", 1));
        String ca = reply(a, ra).path("code").asText(), cb = reply(b, rb).path("code").asText();
        assertThat(List.of(ca, cb)).containsExactlyInAnyOrder("OK", "TAKEN");
        var focus = "OK".equals(ca) ? a : b;
        var viewer = focus == a ? b : a;
        var request = focus == a ? ra : rb;
        var queued = listen(focus.socket(), "/user/queue/move-ack");
        focus.socket().send("/app/room/" + room + "/move",
                Map.of("x", 1900, "y", 284, "seq", 2, "direction", "right", "isMoving", true));
        assertThat(receive(queued).path("code").asText()).isEqualTo("SEATED");
        assertThat(command(focus, room, "SIT", request, Map.of("seatId", 1)).path("code").asText()).isEqualTo("OK");
        UUID settingsRequest = UUID.randomUUID();
        long settingsVersion = command(focus, room, "SYNC", Map.of()).at("/me/settingsVersion").asLong();
        assertThat(command(focus, room, "SETTINGS", settingsRequest,
                Map.of("goal", "가".repeat(81), "showTime", true, "showGoal", true,
                        "settingsVersion", settingsVersion)).path("code").asText())
                .isEqualTo("INVALID");
        var initialSettings = command(focus, room, "SETTINGS", settingsRequest,
                Map.of("goal", "가".repeat(80), "showTime", false, "showGoal", false, "settingsVersion", settingsVersion));
        assertThat(initialSettings.path("code").asText()).isEqualTo("OK");
        settingsVersion = initialSettings.at("/me/settingsVersion").asLong();
        var publicUpdates = listen(viewer.socket(), "/topic/room/" + room + "/study");
        command(viewer, room, "SYNC", Map.of());
        for (boolean time : List.of(false, true)) {
            for (boolean goal : List.of(false, true)) {
                var changed = command(focus, room, "SETTINGS", Map.of("goal", "읽기", "showTime", time, "showGoal", goal,
                        "settingsVersion", settingsVersion));
                settingsVersion = changed.at("/me/settingsVersion").asLong();
                var publicUpdate = receive(publicUpdates);
                assertThat(publicUpdate.path("version")).isEqualTo(changed.path("version"));
                var seat = publicUpdate.at("/seats/0");
                assertThat(seat.has("roomMs")).isEqualTo(time);
                assertThat(seat.has("goal")).isEqualTo(goal);
                assertThat(publicUpdate.has("me")).isFalse();
            }
        }
        clock.time = start.plusSeconds(5);
        assertThat(command(focus, room, "PAUSE", Map.of()).at("/me/todayMs").asLong()).isEqualTo(5000);
        clock.time = start.plusSeconds(15);
        assertThat(command(focus, room, "RESUME", Map.of()).at("/me/todayMs").asLong()).isEqualTo(5000);
        clock.time = start.plusSeconds(17);
        focus.socket().disconnect();
        await().until(() -> redis.opsForZSet().score(KeyFactory.roomMeta(room) + ":grace", focus.guest().id().toString()) != null);
        synchronized (studies) { clock.time = start.plusSeconds(27); }
        var next = enter(focus.guest(), room);
        var restored = command(next, room, "SYNC", Map.of());
        assertThat(restored.at("/me/state").asText()).isEqualTo("FOCUS");
        assertThat(restored.at("/me/todayMs").asLong()).isEqualTo(7000);
        clock.time = start.plusSeconds(28);
        var held = command(next, room, "STAND", Map.of());
        assertThat(held.at("/me/todayMs").asLong()).isEqualTo(8000);
        assertThat(held.at("/me/holdUntil").asLong()).isEqualTo(clock.time.toEpochMilli() + 600_000);
        assertThat(command(viewer, room, "SIT", Map.of("seatId", 1)).path("code").asText()).isEqualTo("TAKEN");
        next.socket().send("/app/room/" + room + "/leave", Map.of());
        await().until(() -> !redis.hasKey(KeyFactory.userRoom(next.guest().id())));
        var moved = enter(next.guest(), other);
        var status = command(moved, other, "SYNC", Map.of());
        assertThat(status.at("/me/todayMs").asLong()).isEqualTo(8000);
        assertThat(status.at("/me/roomMs").asLong()).isZero();
        assertThat(status.at("/me/state").asText()).isEqualTo("FREE");
    }

    @Test
    void redisPositionLossRetainsOnlyCommittedTimeOnFreshJoin() throws Exception {
        Instant start = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        clock.time = start;
        UUID room = study.ids().getFirst();
        var client = enter(issue(), room);
        move(client, room);
        assertThat(command(client, room, "SIT", Map.of("seatId", 1)).path("code").asText()).isEqualTo("OK");
        clock.time = start.plusSeconds(15);
        studies.tick();
        assertThat(db.queryForObject("select focused_ms from study_today where player_id = ?",
                Long.class, client.guest().id())).isEqualTo(15000);
        clock.time = start.plusSeconds(20);
        synchronized (studies) {
            redis.opsForHash().delete(KeyFactory.roomPos(room), client.guest().id().toString());
            studies.tick();
        }
        var rejoined = enter(client.guest(), room);
        var data = command(rejoined, room, "SYNC", Map.of());
        assertThat(data.at("/me/state").asText()).isEqualTo("FREE");
        assertThat(data.at("/me/todayMs").asLong()).isEqualTo(15000);
        assertThat(data.at("/me/roomMs").asLong()).isZero();
        assertThat(db.queryForObject("select started_at is null from study_today where player_id = ?",
                Boolean.class, rejoined.guest().id())).isTrue();
    }

    @Test
    void aFullRoomSendsAConfirmationAndReleasesOnlyTheUnansweredSeat() throws Exception {
        Instant start = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        clock.time = start;
        UUID room = study.ids().getLast();
        Client resting = null;
        Client observer = null;
        int seat = 0;
        for (int y : List.of(393, 668)) {
            for (int side : List.of(-1, 1)) {
                var points = new ArrayList<double[]>();
                for (int offsetY : List.of(-109, 109)) {
                    for (double offsetX : List.of(-100.48, 0.0, 100.48)) {
                        points.add(new double[]{2200 + side * 256 + offsetX, y + offsetY});
                    }
                }
                for (int index = 0; index < 4; index++) {
                    points.add(new double[]{2200 + side * 672 + (index % 2 == 0 ? -73 : 73),
                            y + (index < 2 ? 16 : 138)});
                }
                for (var point : points) {
                    var client = enter(issue(), room);
                    move(client, room, point[0], point[1]);
                    assertThat(command(client, room, "SIT", Map.of("seatId", ++seat)).path("code").asText()).isEqualTo("OK");
                    if (resting == null) {
                        resting = client;
                        assertThat(command(client, room, "PAUSE", Map.of()).path("code").asText()).isEqualTo("OK");
                    }
                    observer = client;
                }
            }
        }
        var topic = listen(observer.socket(), "/topic/room/" + room + "/study");
        command(observer, room, "SYNC", Map.of());
        clock.time = start.plusSeconds(1799);
        studies.tick();
        assertThat(resting.privateQueue().poll(100, TimeUnit.MILLISECONDS)).isNull();
        clock.time = start.plusSeconds(1800);
        studies.tick();
        var confirmation = receive(resting.privateQueue());
        assertThat(confirmation.path("requestId").isNull()).isTrue();
        assertThat(confirmation.at("/me/confirmUntil").asLong()).isEqualTo(start.plusSeconds(1980).toEpochMilli());
        assertThat(receive(topic).path("seats").size()).isEqualTo(40);
        clock.time = start.plusSeconds(1980);
        studies.tick();
        var released = receive(resting.privateQueue());
        assertThat(released.path("requestId").isNull()).isTrue();
        assertThat(released.at("/me/state").asText()).isEqualTo("FREE");
        assertThat(released.at("/me/seatId").isNull()).isTrue();
        assertThat(receive(topic).path("seats").size()).isEqualTo(39);
    }

    @Test
    void switchingAfterReverseKeyLossLeavesOneRoomAndOneDailyCheckpoint() throws Exception {
        Instant start = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        clock.time = start;
        UUID a = study.ids().getFirst(), b = study.ids().get(1);
        var client = enter(issue(), a);
        var user = client.guest().id();
        move(client, a);
        assertThat(command(client, a, "SIT", Map.of("seatId", 1)).path("code").asText()).isEqualTo("OK");
        clock.time = start.plusSeconds(15);
        synchronized (studies) {
            studies.tick();
            redis.delete(KeyFactory.userRoom(user));
        }
        var other = enter(client.guest(), b);
        await().until(() -> !redis.opsForSet().isMember(KeyFactory.roomMembers(a), user.toString()));
        assertThat(studies.roomOf(user)).isEqualTo(b);
        assertThat(command(other, b, "SYNC", Map.of()).at("/me/todayMs").asLong()).isEqualTo(15000);
        move(other, b);
        assertThat(command(other, b, "SIT", Map.of("seatId", 1)).path("code").asText()).isEqualTo("OK");
        clock.time = start.plusSeconds(31);
        studies.tick();
        assertThat(db.queryForObject("select focused_ms from study_today where player_id = ?",
                Long.class, user)).isEqualTo(31000);
        assertThat(command(other, b, "SYNC", Map.of()).at("/me/roomMs").asLong()).isEqualTo(16000);
    }

    @Test
    void evictedSettingsRequestCannotRestorePublicValues() throws Exception {
        clock.time = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        UUID room = study.ids().getFirst();
        var client = enter(issue(), room);
        move(client, room);
        command(client, room, "SIT", Map.of("seatId", 1));
        long before = command(client, room, "SYNC", Map.of()).at("/me/settingsVersion").asLong();
        var open = Map.<String, Object>of("goal", "읽기", "showTime", true, "showGoal", true,
                "settingsVersion", before);
        UUID old = UUID.randomUUID();
        var opened = command(client, room, "SETTINGS", old, open);
        assertThat(opened.at("/seats/0").has("goal")).isTrue();
        var privateResult = command(client, room, "SETTINGS", Map.of("goal", "읽기", "showTime", false,
                "showGoal", false, "settingsVersion", opened.at("/me/settingsVersion").asLong()));
        assertThat(privateResult.path("code").asText()).isEqualTo("OK");
        assertThat(command(client, room, "SETTINGS", old, open).path("code").asText()).isEqualTo("STALE");
        for (int i = 0; i < 128; i++) command(client, room, "SIT", Map.of("seatId", 2));
        var replay = command(client, room, "SETTINGS", old, open);
        assertThat(replay.path("code").asText()).isEqualTo("STALE");
        assertThat(replay.at("/seats/0").has("roomMs")).isFalse();
        assertThat(replay.at("/seats/0").has("goal")).isFalse();
    }
}
