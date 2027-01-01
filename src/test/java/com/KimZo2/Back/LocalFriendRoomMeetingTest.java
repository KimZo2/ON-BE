package com.KimZo2.Back;

import com.KimZo2.Back.domain.friendroom.FriendRoomRepository;
import com.KimZo2.Back.domain.friendroom.FriendRoomService;
import com.KimZo2.Back.domain.friendroom.InviteTokenCipher;
import com.KimZo2.Back.domain.roomparticipation.repository.JoinRepository;
import com.KimZo2.Back.domain.study.RoomLayout;
import com.KimZo2.Back.domain.study.RoomLayouts;
import com.KimZo2.Back.domain.study.StudyService;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
@TestPropertySource(properties = {
        "app.friend-room.enabled=true",
        // Test-only 32-byte key for isolated local test suite.
        "app.friend-room.invite-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
class LocalFriendRoomMeetingTest extends LocalRoomFixture {
    @Autowired FriendRoomService friendRooms;
    @Autowired StudyService studyService;
    @MockitoSpyBean FriendRoomRepository friendRepo;
    @MockitoSpyBean JoinRepository joinRepoSpy;
    @Autowired InviteTokenCipher cipher;
    @Autowired RoomLayouts layouts;

    private final List<UUID> friendRoomIds = new CopyOnWriteArrayList<>();

    @AfterEach
    void cleanFriendRooms() {
        Mockito.reset(friendRepo, joinRepoSpy);
        for (UUID id : friendRoomIds) {
            friendRooms.purgeRoomRedisSafely(id);
            db.update("delete from rooms where id = ?", id);
        }
        friendRoomIds.clear();
    }

    private record CreatedMeetingRoom(
            UUID roomId,
            String inviteToken,
            UUID meetingId,
            Instant meetingEndsAt,
            Instant serverNow,
            int durationHours
    ) {}

    private CreatedMeetingRoom createFriendRoom(Guest owner, String name, int max, Integer hours) throws Exception {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("name", name);
        payload.put("maxParticipants", max);
        if (hours != null) payload.put("durationHours", hours);
        var res = mvc.perform(post("/guest/rooms").cookie(owner.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.isSuccess").value(true))
                .andReturn().getResponse();
        JsonNode data = json.readTree(res.getContentAsByteArray()).path("data");
        UUID roomId = UUID.fromString(data.path("roomId").asText());
        if (!friendRoomIds.contains(roomId)) friendRoomIds.add(roomId);
        return new CreatedMeetingRoom(
                roomId,
                data.path("inviteToken").asText(),
                UUID.fromString(data.path("meetingId").asText()),
                Instant.parse(data.path("meetingEndsAt").asText()),
                Instant.parse(data.path("serverNow").asText()),
                data.path("durationHours").asInt()
        );
    }

    @Test
    void createPreviewJoinMineContractFieldsAndEarlyLeaveKeepsMeetingActive() throws Exception {
        Guest owner = issue();
        Guest guestB = issue();
        var created = createFriendRoom(owner, "계약확인방", 4, null);
        assertThat(created.durationHours()).isEqualTo(4);
        assertThat(Duration.between(created.serverNow(), created.meetingEndsAt())).isEqualTo(Duration.ofHours(4));

        // Preview includes full contract fields
        var previewRes = mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", created.inviteToken()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.meetingId").value(created.meetingId().toString()))
                .andExpect(jsonPath("$.data.meetingState").value("ACTIVE"))
                .andExpect(jsonPath("$.data.durationHours").value(4))
                .andExpect(jsonPath("$.data.retainUntil").isEmpty())
                .andReturn().getResponse();
        JsonNode previewData = json.readTree(previewRes.getContentAsByteArray()).path("data");
        assertThat(Instant.parse(previewData.path("serverNow").asText())).isNotNull();
        assertThat(Instant.parse(previewData.path("meetingEndsAt").asText())).isEqualTo(created.meetingEndsAt());

        // Mine includes full contract fields
        mvc.perform(get("/guest/rooms/mine").cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].meetingId").value(created.meetingId().toString()))
                .andExpect(jsonPath("$.data[0].meetingState").value("ACTIVE"))
                .andExpect(jsonPath("$.data[0].durationHours").value(4))
                .andExpect(jsonPath("$.data[0].retainUntil").isEmpty())
                .andExpect(jsonPath("$.data[0].serverNow").isNotEmpty());

        // Actual join includes full contract fields
        var bSock = connect(guestB, null);
        var bJoin = listen(bSock, "/user/queue/join");
        bSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
        var joined = receive(bJoin);
        assertThat(joined.path("message").asText()).isEqualTo("OK");
        assertThat(joined.path("meetingId").asText()).isEqualTo(created.meetingId().toString());
        assertThat(joined.path("meetingState").asText()).isEqualTo("ACTIVE");
        assertThat(Instant.parse(joined.path("meetingEndsAt").asText())).isEqualTo(created.meetingEndsAt());
        assertThat(Instant.parse(joined.path("serverNow").asText())).isNotNull();
        assertThat(joined.path("retainUntil").isNull()).isTrue();
        assertThat(joined.path("durationHours").asInt()).isEqualTo(4);

        // Early leave: everyone leaves -> meeting stays ACTIVE until scheduled meetingEndsAt
        bSock.send("/app/room/" + created.roomId() + "/leave", Map.of());
        await().until(() -> !redis.opsForSet().isMember(KeyFactory.roomMembers(created.roomId()), guestB.id().toString()));
        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", created.inviteToken()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.meetingState").value("ACTIVE"))
                .andExpect(jsonPath("$.data.meetingId").value(created.meetingId().toString()))
                .andExpect(jsonPath("$.data.currentParticipants").value(0));

        // Public school room regression: meeting fields are null
        UUID schoolRoom = study.ids().getFirst();
        var sSock = connect(owner, null);
        var sJoin = listen(sSock, "/user/queue/join");
        var schoolJoined = join(sSock, schoolRoom, sJoin);
        assertThat(schoolJoined.path("message").asText()).isEqualTo("OK");
        assertThat(schoolJoined.path("meetingId").isNull()).isTrue();
        assertThat(schoolJoined.path("meetingState").isNull()).isTrue();
        assertThat(schoolJoined.path("meetingEndsAt").isNull()).isTrue();
        assertThat(schoolJoined.path("retainUntil").isNull()).isTrue();
        assertThat(schoolJoined.path("durationHours").isNull()).isTrue();
    }

    @Test
    void extendWindowPermissionsGraceConcurrencyAndMeetingTopicIsolation() throws Exception {
        Guest owner = issue();
        Guest guestB = issue();
        Guest outsider = issue();
        var created = createFriendRoom(owner, "연장테스트방", 4, 4);

        // Missing header, non-guest, missing body -> 403 / 400
        mvc.perform(post("/guest/rooms/" + created.roomId() + "/meeting/extend")
                        .cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("meetingId", created.meetingId(), "expectedEndsAt", created.meetingEndsAt()))))
                .andExpect(status().isForbidden());
        mvc.perform(post("/guest/rooms/" + created.roomId() + "/meeting/extend")
                        .header("Authorization", bearer()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("meetingId", created.meetingId(), "expectedEndsAt", created.meetingEndsAt()))))
                .andExpect(status().isForbidden());
        mvc.perform(post("/guest/rooms/" + created.roomId() + "/meeting/extend")
                        .cookie(owner.cookie()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("meetingId", created.meetingId()))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));

        // Non-participant (even owner who has not joined!) -> 403 ACCESS_DENIED
        mvc.perform(post("/guest/rooms/" + created.roomId() + "/meeting/extend")
                        .cookie(owner.cookie()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("meetingId", created.meetingId(), "expectedEndsAt", created.meetingEndsAt()))))
                .andExpect(status().isForbidden());

        // Owner & Guest B join and subscribe to /topic/room/{roomId}/meeting
        var oSock = connect(owner, null);
        var oJoin = listen(oSock, "/user/queue/join");
        oSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(oJoin).path("message").asText()).isEqualTo("OK");
        var oMeetingTopic = listen(oSock, "/topic/room/" + created.roomId() + "/meeting");

        var bSock = connect(guestB, null);
        var bJoin = listen(bSock, "/user/queue/join");
        bSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
        assertThat(receive(bJoin).path("message").asText()).isEqualTo("OK");
        var bMeetingTopic = listen(bSock, "/topic/room/" + created.roomId() + "/meeting");

        // Outsider & public school guest cannot subscribe to /topic/room/{roomId}/meeting
        var outSock = connect(outsider, null);
        var outJoin = listen(outSock, "/user/queue/join");
        UUID schoolRoom = study.ids().getFirst();
        assertThat(join(outSock, schoolRoom, outJoin).path("message").asText()).isEqualTo("OK");
        var outFriendTopic = listen(outSock, "/topic/room/" + created.roomId() + "/meeting");
        var outSchoolTopic = listen(outSock, "/topic/room/" + schoolRoom + "/meeting");

        // Too early (> 30 min remaining) -> 409 MEETING_EXTEND_TOO_EARLY
        mvc.perform(post("/guest/rooms/" + created.roomId() + "/meeting/extend")
                        .cookie(owner.cookie()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("meetingId", created.meetingId(), "expectedEndsAt", created.meetingEndsAt()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("MEETING_EXTEND_TOO_EARLY"));

        // Move ends_at to 29 minutes from now (inside 30-minute window)
        Instant nearEnd = Instant.now().plus(Duration.ofMinutes(29)).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ? where id = ?", Timestamp.from(nearEnd), created.meetingId());

        // Grace-disconnected participant cannot extend -> 403
        bSock.disconnect();
        await().until(() -> redis.opsForZSet().score(KeyFactory.roomMeta(created.roomId()) + ":grace", guestB.id().toString()) != null);
        mvc.perform(post("/guest/rooms/" + created.roomId() + "/meeting/extend")
                        .cookie(guestB.cookie()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("meetingId", created.meetingId(), "expectedEndsAt", nearEnd))))
                .andExpect(status().isForbidden());

        // Guest B reconnects -> can now participate in concurrent extend race
        var bReconnected = connect(guestB, null);
        var bReJoin = listen(bReconnected, "/user/queue/join");
        bReconnected.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(bReJoin).path("message").asText()).isEqualTo("ALREADY");
        var bReTopic = listen(bReconnected, "/topic/room/" + created.roomId() + "/meeting");
        Thread.sleep(150);

        // Concurrent extend race for the same expectedEndsAt -> exactly one 200 (+2h) and one 409 MEETING_ALREADY_EXTENDED
        String extendBody = json.writeValueAsString(Map.of("meetingId", created.meetingId(), "expectedEndsAt", nearEnd));
        var barrier = new CyclicBarrier(2);
        List<JsonNode> responses;
        List<Integer> statuses;
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<org.springframework.mock.web.MockHttpServletResponse> f1 = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                return mvc.perform(post("/guest/rooms/" + created.roomId() + "/meeting/extend")
                                .cookie(owner.cookie()).header("X-ON-Guest", "1")
                                .contentType(MediaType.APPLICATION_JSON).content(extendBody))
                        .andReturn().getResponse();
            });
            Future<org.springframework.mock.web.MockHttpServletResponse> f2 = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                return mvc.perform(post("/guest/rooms/" + created.roomId() + "/meeting/extend")
                                .cookie(guestB.cookie()).header("X-ON-Guest", "1")
                                .contentType(MediaType.APPLICATION_JSON).content(extendBody))
                        .andReturn().getResponse();
            });
            var r1 = f1.get(5, TimeUnit.SECONDS);
            var r2 = f2.get(5, TimeUnit.SECONDS);
            statuses = List.of(r1.getStatus(), r2.getStatus());
            responses = List.of(json.readTree(r1.getContentAsByteArray()), json.readTree(r2.getContentAsByteArray()));
        }
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        Instant expectedNewEndsAt = nearEnd.plus(Duration.ofMinutes(120));

        for (int i = 0; i < 2; i++) {
            JsonNode body = responses.get(i);
            if (statuses.get(i) == 200) {
                assertThat(body.path("isSuccess").asBoolean()).isTrue();
                assertThat(body.at("/data/extendedByMinutes").asInt()).isEqualTo(120);
                assertThat(Instant.parse(body.at("/data/previousEndsAt").asText())).isEqualTo(nearEnd);
                assertThat(Instant.parse(body.at("/data/meetingEndsAt").asText())).isEqualTo(expectedNewEndsAt);
                assertThat(Instant.parse(body.at("/data/serverNow").asText())).isNotNull();
            } else {
                assertThat(body.path("isSuccess").asBoolean()).isFalse();
                assertThat(body.at("/error/code").asText()).isEqualTo("MEETING_ALREADY_EXTENDED");
                assertThat(body.at("/data/meetingState").asText()).isEqualTo("ACTIVE");
                assertThat(body.at("/data/meetingId").asText()).isEqualTo(created.meetingId().toString());
                assertThat(Instant.parse(body.at("/data/meetingEndsAt").asText())).isEqualTo(expectedNewEndsAt);
                assertThat(Instant.parse(body.at("/data/serverNow").asText())).isNotNull();
            }
        }

        // DB ends_at extended ONLY once (+120m)
        Instant dbEndsAt = db.queryForObject("select ends_at from room_meetings where id = ?", Instant.class, created.meetingId());
        assertThat(dbEndsAt).isEqualTo(expectedNewEndsAt);

        // Both connected participants receive EXTENDED event; outsider receives nothing
        JsonNode oEvt = receive(oMeetingTopic);
        JsonNode bEvt = receive(bReTopic);
        for (JsonNode evt : List.of(oEvt, bEvt)) {
            assertThat(evt.path("type").asText()).isEqualTo("EXTENDED");
            assertThat(evt.path("roomId").asText()).isEqualTo(created.roomId().toString());
            assertThat(evt.path("meetingId").asText()).isEqualTo(created.meetingId().toString());
            assertThat(Instant.parse(evt.path("previousEndsAt").asText())).isEqualTo(nearEnd);
            assertThat(Instant.parse(evt.path("meetingEndsAt").asText())).isEqualTo(expectedNewEndsAt);
            assertThat(Instant.parse(evt.path("serverNow").asText())).isNotNull();
        }
        assertThat(outFriendTopic.poll(300, TimeUnit.MILLISECONDS)).isNull();
        assertThat(outSchoolTopic.poll(100, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void meetingEndUsesScheduledEndsAtForRetentionSettlesStudyOnceAndNotifiesParticipants() throws Exception {
        Guest owner = issue();
        Guest bystander = issue();
        var created = createFriendRoom(owner, "종료정산방", 4, 4);
        var otherRoom = createFriendRoom(bystander, "다른방유지", 4, 4);
        RoomLayout layout = layouts.require("club-solo-v1-4");
        RoomLayout.SeatPoint seat1 = layout.seats().get(1);

        // Owner joins, subscribes to meeting topic, sits and focuses
        var oSock = connect(owner, null);
        var oJoin = listen(oSock, "/user/queue/join");
        oSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(oJoin).path("message").asText()).isEqualTo("OK");
        var oMeeting = listen(oSock, "/topic/room/" + created.roomId() + "/meeting");
        var oMove = listen(oSock, "/user/queue/move-ack");
        var oStudy = listen(oSock, "/user/queue/study");
        oSock.send("/app/room/" + created.roomId() + "/move", Map.of("x", seat1.accessX(), "y", seat1.accessY(),
                "seq", 1, "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(oMove).path("ok").asBoolean()).isTrue();
        oSock.send("/app/room/" + created.roomId() + "/study", Map.of("action", "SIT",
                "requestId", UUID.randomUUID().toString(), "seatId", 1));
        assertThat(receive(oStudy).path("code").asText()).isEqualTo("OK");

        // Bystander joins another friend room
        var bSock = connect(bystander, null);
        var bJoin = listen(bSock, "/user/queue/join");
        bSock.send("/app/room/" + otherRoom.roomId() + "/join", Map.of());
        assertThat(receive(bJoin).path("message").asText()).isEqualTo("OK");

        Thread.sleep(600);

        // Simulate delayed end: scheduled ends_at was 5 seconds ago
        Instant scheduledEndsAt = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ? where id = ?", Timestamp.from(scheduledEndsAt), created.meetingId());

        // Before scheduler runs, extend returns 409 MEETING_ENDED
        mvc.perform(post("/guest/rooms/" + created.roomId() + "/meeting/extend")
                        .cookie(owner.cookie()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("meetingId", created.meetingId(), "expectedEndsAt", scheduledEndsAt))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("MEETING_ENDED"));

        // Run endMeetingIfDue -> returns true first time, false on idempotent second call
        assertThat(friendRooms.endMeetingIfDue(created.roomId())).isTrue();
        assertThat(friendRooms.endMeetingIfDue(created.roomId())).isFalse();

        Instant expectedRetainUntil = scheduledEndsAt.plus(Duration.ofDays(30));

        // Participant receives ENDED event with scheduled endedAt and retainUntil
        JsonNode endedEvt = receive(oMeeting);
        assertThat(endedEvt.path("type").asText()).isEqualTo("ENDED");
        assertThat(endedEvt.path("roomId").asText()).isEqualTo(created.roomId().toString());
        assertThat(endedEvt.path("meetingId").asText()).isEqualTo(created.meetingId().toString());
        assertThat(Instant.parse(endedEvt.path("endedAt").asText())).isEqualTo(scheduledEndsAt);
        assertThat(Instant.parse(endedEvt.path("retainUntil").asText())).isEqualTo(expectedRetainUntil);
        assertThat(Instant.parse(endedEvt.path("serverNow").asText())).isNotNull();

        // DB retain_until is based on scheduledEndsAt, not execution time
        Instant dbRetainUntil = db.queryForObject("select retain_until from rooms where id = ?", Instant.class, created.roomId());
        assertThat(dbRetainUntil).isEqualTo(expectedRetainUntil);

        // Study time settled once (and started_at cleared)
        Long settledMs = db.queryForObject("select focused_ms from study_today where player_id = ?", Long.class, owner.id());
        Timestamp startedAt = db.queryForObject("select started_at from study_today where player_id = ?", Timestamp.class, owner.id());
        assertThat(settledMs).isNotNull().isGreaterThanOrEqualTo(0L);
        assertThat(startedAt).isNull();
        Thread.sleep(200);
        friendRooms.endMeetingIfDue(created.roomId());
        Long settledAgain = db.queryForObject("select focused_ms from study_today where player_id = ?", Long.class, owner.id());
        assertThat(settledAgain).isEqualTo(settledMs);

        // Redis cleaned up completely for ended room, while other room stays intact
        assertThat(redis.hasKey(KeyFactory.roomMeta(created.roomId()))).isFalse();
        assertThat(redis.opsForValue().get(KeyFactory.userRoom(owner.id()))).isNull();
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(otherRoom.roomId()), bystander.id().toString())).isTrue();

        // Preview and mine show RETAINED without mutating state
        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", created.inviteToken()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.meetingState").value("RETAINED"))
                .andExpect(jsonPath("$.data.meetingId").isEmpty())
                .andExpect(jsonPath("$.data.meetingEndsAt").isEmpty())
                .andExpect(jsonPath("$.data.retainUntil").value(expectedRetainUntil.toString()))
                .andExpect(jsonPath("$.data.currentParticipants").value(0))
                .andExpect(jsonPath("$.data.full").value(false));

        mvc.perform(get("/guest/rooms/mine").cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].meetingState").value("RETAINED"))
                .andExpect(jsonPath("$.data[0].retainUntil").value(expectedRetainUntil.toString()));

        // Empty room (nobody ever joined) also transitions to 30-day retention on schedule
        var emptyRoom = createFriendRoom(owner, "빈방종료", 4, 6);
        Instant emptyEndsAt = Instant.now().minusSeconds(10).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ? where id = ?", Timestamp.from(emptyEndsAt), emptyRoom.meetingId());
        assertThat(friendRooms.endMeetingIfDue(emptyRoom.roomId())).isTrue();
        Instant emptyRetain = db.queryForObject("select retain_until from rooms where id = ?", Instant.class, emptyRoom.roomId());
        assertThat(emptyRetain).isEqualTo(emptyEndsAt.plus(Duration.ofDays(30)));
    }

    @Test
    void rejoinDuringRetentionRestartsWithOriginalDurationPreservesOnFailureAndIsolatesOldEndScreen() throws Exception {
        Guest owner = issue();
        Guest guestB = issue();
        Guest guestC = issue();
        var created = createFriendRoom(owner, "재입장6시간방", 4, 6);

        // Owner joins Meeting 1, then Meeting 1 ends -> Owner remains on old socket (end screen)
        var oSock = connect(owner, null);
        var oJoin = listen(oSock, "/user/queue/join");
        oSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(oJoin).path("message").asText()).isEqualTo("OK");
        var oMeeting = listen(oSock, "/topic/room/" + created.roomId() + "/meeting");
        var oMsg = listen(oSock, "/topic/room/" + created.roomId() + "/msg");
        Thread.sleep(100);

        Instant endedAt = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ? where id = ?", Timestamp.from(endedAt), created.meetingId());
        assertThat(friendRooms.endMeetingIfDue(created.roomId())).isTrue();
        assertThat(receive(oMeeting).path("type").asText()).isEqualTo("ENDED");
        oMsg.clear();

        // Non-owner without invite cannot rejoin retained room -> INVALID_INVITE, stays RETAINED
        var bSock = connect(guestB, null);
        var bJoin = listen(bSock, "/user/queue/join");
        bSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(bJoin).path("message").asText()).isEqualTo("INVALID_INVITE");
        assertThat(db.queryForObject("select count(*) from room_meetings where room_id = ? and ended_at is null",
                Integer.class, created.roomId())).isZero();

        // Failed join from DB error during room switch from public school room:
        // stays RETAINED AND preserves previous school room seat/timer!
        UUID schoolRoom = study.ids().getFirst();
        assertThat(join(bSock, schoolRoom, bJoin).path("message").asText()).isEqualTo("OK");
        var bMove = listen(bSock, "/user/queue/move-ack");
        var bStudy = listen(bSock, "/user/queue/study");
        bSock.send("/app/room/" + schoolRoom + "/move", Map.of("x", 1843.52, "y", 284, "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(bMove).path("ok").asBoolean()).isTrue();
        bSock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SIT",
                "requestId", UUID.randomUUID().toString(), "seatId", 1));
        assertThat(receive(bStudy).path("code").asText()).isEqualTo("OK");

        doThrow(new QueryTimeoutException("simulated db commit timeout"))
                .when(friendRepo).findActiveByIdForUpdate(eq(created.roomId()));
        try {
            bSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
            assertThat(receive(bJoin).path("message").asText()).isEqualTo("ERROR");
            // Room stayed RETAINED
            assertThat(db.queryForObject("select count(*) from room_meetings where room_id = ? and ended_at is null",
                    Integer.class, created.roomId())).isZero();
            // School room seat & focus preserved
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(guestB.id()))).isEqualTo(schoolRoom.toString());
            bSock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC",
                    "requestId", UUID.randomUUID().toString()));
            var synced = receive(bStudy);
            assertThat(synced.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(synced.at("/me/seatId").asInt()).isEqualTo(1);
        } finally {
            Mockito.reset(friendRepo);
        }

        // Concurrent explicit rejoin by Guest B and Guest C -> starts exactly ONE new 6-hour meeting!
        var cSock = connect(guestC, null);
        var cJoin = listen(cSock, "/user/queue/join");
        var barrier = new CyclicBarrier(2);
        JsonNode bRejoinRes;
        JsonNode cRejoinRes;
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<JsonNode> fb = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                bSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
                return receive(bJoin);
            });
            Future<JsonNode> fc = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                cSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
                return receive(cJoin);
            });
            bRejoinRes = fb.get(5, TimeUnit.SECONDS);
            cRejoinRes = fc.get(5, TimeUnit.SECONDS);
        }
        assertThat(bRejoinRes.path("message").asText()).isEqualTo("OK");
        assertThat(cRejoinRes.path("message").asText()).isEqualTo("OK");
        UUID newMeetingId = UUID.fromString(bRejoinRes.path("meetingId").asText());
        assertThat(newMeetingId).isNotEqualTo(created.meetingId());
        assertThat(UUID.fromString(cRejoinRes.path("meetingId").asText())).isEqualTo(newMeetingId);
        assertThat(bRejoinRes.path("meetingState").asText()).isEqualTo("ACTIVE");
        assertThat(bRejoinRes.path("durationHours").asInt()).isEqualTo(6);
        assertThat(Duration.between(
                Instant.parse(bRejoinRes.path("serverNow").asText()),
                Instant.parse(bRejoinRes.path("meetingEndsAt").asText())
        )).isCloseTo(Duration.ofHours(6), Duration.ofSeconds(5));
        assertThat(db.queryForObject("select retain_until from rooms where id = ?", Instant.class, created.roomId())).isNull();

        // Owner still on Meeting 1's end screen does NOT receive Meeting 2's msg or meeting events!
        assertThat(oMsg.poll(300, TimeUnit.MILLISECONDS)).isNull();
        assertThat(oMeeting.poll(100, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void retentionExpiryBlocksBeforeDeleteDeletesRoomPreservesStudyAndRecoversFromRedisFailure() throws Exception {
        Guest owner = issue();
        Guest guestB = issue();
        var doomed = createFriendRoom(owner, "만료삭제방", 4, 4);
        var survivor = createFriendRoom(owner, "보존되는다른방", 4, 4);

        // Record personal study time for owner
        db.update("""
                insert into study_today (player_id, study_day, focused_ms, started_at)
                values (?, current_date, 123456, null)
                on conflict (player_id) do update set focused_ms = 123456
                """, owner.id());

        // Transition doomed room to expired retention (retain_until in the past, before deletion runs)
        Instant pastEnd = Instant.now().minus(Duration.ofDays(31)).truncatedTo(ChronoUnit.MICROS);
        Instant pastRetain = pastEnd.plus(Duration.ofDays(30));
        db.update("update room_meetings set ends_at = ?, ended_at = ? where id = ?",
                Timestamp.from(pastEnd), Timestamp.from(pastEnd), doomed.meetingId());
        db.update("update rooms set retain_until = ? where id = ?", Timestamp.from(pastRetain), doomed.roomId());

        // Deletion delay protection: preview -> 404 INVITE_INVALID, copy -> 404, mine -> excluded, join -> CLOSED_OR_NOT_FOUND
        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", doomed.inviteToken()))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("INVITE_INVALID"));
        mvc.perform(post("/guest/rooms/" + doomed.roomId() + "/invite/copy")
                        .cookie(owner.cookie()).header("X-ON-Guest", "1"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/guest/rooms/mine").cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].roomId").value(survivor.roomId().toString()));

        var bSock = connect(guestB, null);
        var bJoin = listen(bSock, "/user/queue/join");
        bSock.send("/app/room/" + doomed.roomId() + "/join", Map.of("inviteToken", doomed.inviteToken()));
        assertThat(receive(bJoin).path("message").asText()).isEqualTo("CLOSED_OR_NOT_FOUND");

        // Run deletion -> deletes room, invites, meetings; preserves study_today and survivor room
        assertThat(friendRooms.deleteExpiredRoomIfDue(doomed.roomId())).isTrue();
        assertThat(friendRooms.deleteExpiredRoomIfDue(doomed.roomId())).isFalse();
        assertThat(db.queryForObject("select count(*) from rooms where id = ?", Integer.class, doomed.roomId())).isZero();
        assertThat(db.queryForObject("select count(*) from room_invites where room_id = ?", Integer.class, doomed.roomId())).isZero();
        assertThat(db.queryForObject("select count(*) from room_meetings where room_id = ?", Integer.class, doomed.roomId())).isZero();
        assertThat(db.queryForObject("select focused_ms from study_today where player_id = ?", Long.class, owner.id())).isEqualTo(123456L);
        assertThat(db.queryForObject("select count(*) from rooms where id = ?", Integer.class, survivor.roomId())).isEqualTo(1);
        assertThat(redis.hasKey(KeyFactory.roomMeta(doomed.roomId()))).isFalse();

        // Orphaned Redis recovery: simulate stale Redis metadata left behind after DB transitioned to RETAINED
        Instant survivorEnd = Instant.now().minusSeconds(10).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ?, ended_at = ? where id = ?",
                Timestamp.from(survivorEnd), Timestamp.from(survivorEnd), survivor.meetingId());
        db.update("update rooms set retain_until = ? where id = ?",
                Timestamp.from(survivorEnd.plus(Duration.ofDays(30))), survivor.roomId());
        assertThat(redis.hasKey(KeyFactory.roomMeta(survivor.roomId()))).isTrue();
        friendRooms.reconcileOrphanedFriendRooms(Instant.now());
        assertThat(redis.hasKey(KeyFactory.roomMeta(survivor.roomId()))).isFalse();
    }

    @Test
    void extendVsEndRaceIsSerializedAndNeverAppliesBoth() throws Exception {
        Guest owner = issue();
        var created = createFriendRoom(owner, "연장종료경합방", 4, 4);

        var oSock = connect(owner, null);
        var oJoin = listen(oSock, "/user/queue/join");
        oSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(oJoin).path("message").asText()).isEqualTo("OK");

        // Set ends_at to 1 second in the past so endMeetingIfDue will try to close while extend tries to extend
        Instant pastEnd = Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ? where id = ?", Timestamp.from(pastEnd), created.meetingId());

        String extendBody = json.writeValueAsString(Map.of("meetingId", created.meetingId(), "expectedEndsAt", pastEnd));
        var barrier = new CyclicBarrier(2);
        int extendStatus;
        boolean ended;
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Integer> fExtend = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                return mvc.perform(post("/guest/rooms/" + created.roomId() + "/meeting/extend")
                                .cookie(owner.cookie()).header("X-ON-Guest", "1")
                                .contentType(MediaType.APPLICATION_JSON).content(extendBody))
                        .andReturn().getResponse().getStatus();
            });
            Future<Boolean> fEnd = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                return friendRooms.endMeetingIfDue(created.roomId());
            });
            extendStatus = fExtend.get(5, TimeUnit.SECONDS);
            ended = fEnd.get(5, TimeUnit.SECONDS);
        }
        assertThat(ended).isTrue();
        assertThat(extendStatus).isIn(403, 409);
        assertThat(db.queryForObject("select ended_at from room_meetings where id = ?", Instant.class, created.meetingId()))
                .isEqualTo(pastEnd);
    }

    @Test
    void rejoinVsDeleteRaceLazyDuePreviewAndOfflineRecovery() throws Exception {
        Guest owner = issue();
        Guest guestB = issue();

        // 1) Lazy preview when ends_at passed (before scheduler runs): returns RETAINED without mutating DB
        var lazyRoom = createFriendRoom(owner, "지연미리보기방", 4, 8);
        Instant lazyEndsAt = Instant.now().minusSeconds(15).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ? where id = ?", Timestamp.from(lazyEndsAt), lazyRoom.meetingId());
        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", lazyRoom.inviteToken()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.meetingState").value("RETAINED"))
                .andExpect(jsonPath("$.data.meetingId").isEmpty())
                .andExpect(jsonPath("$.data.retainUntil").value(lazyEndsAt.plus(Duration.ofDays(30)).toString()));
        // DB was not mutated by preview
        assertThat(db.queryForObject("select ended_at from room_meetings where id = ?", Timestamp.class, lazyRoom.meetingId())).isNull();

        // 2) Rejoin vs Delete race when still within retention (now < retain_until): rejoin wins, delete returns false
        var activeRetain = createFriendRoom(owner, "재입장승리경합방", 4, 4);
        Instant recentEnd = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ?, ended_at = ? where id = ?",
                Timestamp.from(recentEnd), Timestamp.from(recentEnd), activeRetain.meetingId());
        db.update("update rooms set retain_until = ? where id = ?",
                Timestamp.from(Instant.now().plus(Duration.ofDays(1))), activeRetain.roomId());

        var bSock = connect(guestB, null);
        var bJoin = listen(bSock, "/user/queue/join");
        var race1 = new CyclicBarrier(2);
        String joinStatus1;
        boolean deleted1;
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> fj = exec.submit(() -> {
                race1.await(2, TimeUnit.SECONDS);
                bSock.send("/app/room/" + activeRetain.roomId() + "/join", Map.of("inviteToken", activeRetain.inviteToken()));
                return receive(bJoin).path("message").asText();
            });
            Future<Boolean> fd = exec.submit(() -> {
                race1.await(2, TimeUnit.SECONDS);
                return friendRooms.deleteExpiredRoomIfDue(activeRetain.roomId());
            });
            joinStatus1 = fj.get(5, TimeUnit.SECONDS);
            deleted1 = fd.get(5, TimeUnit.SECONDS);
        }
        assertThat(joinStatus1).isEqualTo("OK");
        assertThat(deleted1).isFalse();
        assertThat(db.queryForObject("select count(*) from rooms where id = ?", Integer.class, activeRetain.roomId())).isEqualTo(1);

        // 3) Rejoin vs Delete race when expired (now >= retain_until): delete wins, rejoin rejected and Redis clean
        var expiredRace = createFriendRoom(owner, "삭제승리경합방", 4, 4);
        Instant oldEnd = Instant.now().minus(Duration.ofDays(31)).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ?, ended_at = ? where id = ?",
                Timestamp.from(oldEnd), Timestamp.from(oldEnd), expiredRace.meetingId());
        db.update("update rooms set retain_until = ? where id = ?",
                Timestamp.from(oldEnd.plus(Duration.ofDays(30))), expiredRace.roomId());

        var race2 = new CyclicBarrier(2);
        String joinStatus2;
        boolean deleted2;
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> fj = exec.submit(() -> {
                race2.await(2, TimeUnit.SECONDS);
                bSock.send("/app/room/" + expiredRace.roomId() + "/join", Map.of("inviteToken", expiredRace.inviteToken()));
                return receive(bJoin).path("message").asText();
            });
            Future<Boolean> fd = exec.submit(() -> {
                race2.await(2, TimeUnit.SECONDS);
                return friendRooms.deleteExpiredRoomIfDue(expiredRace.roomId());
            });
            joinStatus2 = fj.get(5, TimeUnit.SECONDS);
            deleted2 = fd.get(5, TimeUnit.SECONDS);
        }
        assertThat(joinStatus2).isEqualTo("CLOSED_OR_NOT_FOUND");
        assertThat(deleted2).isTrue();
        assertThat(db.queryForObject("select count(*) from rooms where id = ?", Integer.class, expiredRace.roomId())).isZero();

        // 4) Server offline > 30 days recovery: unclosed meeting whose ends_at + 30d <= now is ended and deleted in one pass
        var offlineRoom = createFriendRoom(owner, "장기중단복구방", 4, 4);
        Instant ancientEnd = Instant.now().minus(Duration.ofDays(35)).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ? where id = ?", Timestamp.from(ancientEnd), offlineRoom.meetingId());
        friendRooms.processLifecycle();
        assertThat(db.queryForObject("select count(*) from rooms where id = ?", Integer.class, offlineRoom.roomId())).isZero();
        assertThat(redis.hasKey(KeyFactory.roomMeta(offlineRoom.roomId()))).isFalse();
    }

    @Test
    void delayedFinalizeOfEndedM1NeverCorruptsRestartedM2RedisConnectionsOrStudy() throws Exception {
        Guest owner = issue();
        Guest guestB = issue();
        var created = createFriendRoom(owner, "세대격리경합방", 4, 4);
        RoomLayout layout = layouts.require("club-solo-v1-4");
        RoomLayout.SeatPoint seat1 = layout.seats().get(1);

        // Owner A joins M1, subscribes to meeting topic, sits & focuses on seat 1
        var aSock = connect(owner, null);
        var aJoin = listen(aSock, "/user/queue/join");
        aSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(aJoin).path("message").asText()).isEqualTo("OK");
        var aMeeting = listen(aSock, "/topic/room/" + created.roomId() + "/meeting");
        var aMove = listen(aSock, "/user/queue/move-ack");
        var aStudy = listen(aSock, "/user/queue/study");
        aSock.send("/app/room/" + created.roomId() + "/move", Map.of("x", seat1.accessX(), "y", seat1.accessY(),
                "seq", 1, "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(aMove).path("ok").asBoolean()).isTrue();
        aSock.send("/app/room/" + created.roomId() + "/study", Map.of("action", "SIT",
                "requestId", UUID.randomUUID().toString(), "seatId", 1));
        assertThat(receive(aStudy).path("code").asText()).isEqualTo("OK");
        Thread.sleep(300);

        // Phase 1: M1 reaches ends_at and DB commit closes M1 (simulating preemption or another instance
        // committing DB before local finalizeEndedMeeting runs).
        Instant scheduledEndsAt = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ? where id = ?", Timestamp.from(scheduledEndsAt), created.meetingId());
        FriendRoomService.EndedEvent endedM1 = friendRooms.closeMeetingInDbIfDue(created.roomId());
        assertThat(endedM1).isNotNull();
        assertThat(endedM1.meetingId()).isEqualTo(created.meetingId());

        // Phase 2: Before finalizeEndedMeeting(M1) runs, Guest B rejoins with valid invite -> starts M2!
        var bSock = connect(guestB, null);
        var bJoin = listen(bSock, "/user/queue/join");
        bSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
        JsonNode bJoined = receive(bJoin);
        assertThat(bJoined.path("message").asText()).isEqualTo("OK");
        assertThat(bJoined.path("count").asInt()).isEqualTo(1);
        UUID m2Id = UUID.fromString(bJoined.path("meetingId").asText());
        assertThat(m2Id).isNotEqualTo(created.meetingId());

        var bMeeting = listen(bSock, "/topic/room/" + created.roomId() + "/meeting");
        var bMove = listen(bSock, "/user/queue/move-ack");
        var bStudy = listen(bSock, "/user/queue/study");
        bSock.send("/app/room/" + created.roomId() + "/move", Map.of("x", seat1.accessX(), "y", seat1.accessY(),
                "seq", 1, "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(bMove).path("ok").asBoolean()).isTrue();
        bSock.send("/app/room/" + created.roomId() + "/study", Map.of("action", "SIT",
                "requestId", UUID.randomUUID().toString(), "seatId", 1));
        assertThat(receive(bStudy).path("code").asText()).isEqualTo("OK");

        // Phase 3: Delayed finalizeEndedMeeting(M1) now runs!
        friendRooms.finalizeEndedMeeting(endedM1);

        // M1 participant A is settled and receives ENDED(M1)
        JsonNode aEnded = receive(aMeeting);
        assertThat(aEnded.path("type").asText()).isEqualTo("ENDED");
        assertThat(aEnded.path("meetingId").asText()).isEqualTo(created.meetingId().toString());
        assertThat(db.queryForObject("select started_at from study_today where player_id = ?", Timestamp.class, owner.id())).isNull();

        // M2 participant B does NOT receive ENDED(M1), Redis M2 is intact, and StudyService M2 seat/focus is intact!
        assertThat(bMeeting.poll(300, TimeUnit.MILLISECONDS)).isNull();
        assertThat(redis.opsForHash().get(KeyFactory.roomMeta(created.roomId()), "meetingId")).isEqualTo(m2Id.toString());
        assertThat(redis.opsForSet().members(KeyFactory.roomMembers(created.roomId()))).containsExactly(guestB.id().toString());
        assertThat(redis.opsForValue().get(KeyFactory.userRoom(guestB.id()))).isEqualTo(created.roomId().toString());

        bSock.send("/app/room/" + created.roomId() + "/study", Map.of("action", "SYNC",
                "requestId", UUID.randomUUID().toString()));
        JsonNode bSynced = receive(bStudy);
        assertThat(bSynced.path("code").asText()).isEqualTo("OK");
        assertThat(bSynced.at("/me/state").asText()).isEqualTo("FOCUS");
        assertThat(bSynced.at("/me/seatId").asInt()).isEqualTo(1);
    }

    @Test
    void expiryBetweenAuthorizeJoinAndCommitJoinSettlesM1NotifiesAAndStartsCleanM2() throws Exception {
        Guest owner = issue();
        Guest guestB = issue();
        Guest guestC = issue();
        RoomLayout layout = layouts.require("club-solo-v1-4");
        RoomLayout.SeatPoint seat1 = layout.seats().get(1);

        // --- Part 1: Valid invite join across authorizeJoin -> commitJoin expiry boundary ---
        var created = createFriendRoom(owner, "경계전환정상방", 4, 4);
        var aSock = connect(owner, null);
        var aJoin = listen(aSock, "/user/queue/join");
        aSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(aJoin).path("message").asText()).isEqualTo("OK");
        var aMeeting = listen(aSock, "/topic/room/" + created.roomId() + "/meeting");
        var aMsg = listen(aSock, "/topic/room/" + created.roomId() + "/msg");
        var aMove = listen(aSock, "/user/queue/move-ack");
        var aStudy = listen(aSock, "/user/queue/study");
        aSock.send("/app/room/" + created.roomId() + "/move", Map.of("x", seat1.accessX(), "y", seat1.accessY(),
                "seq", 1, "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(aMove).path("ok").asBoolean()).isTrue();
        aSock.send("/app/room/" + created.roomId() + "/study", Map.of("action", "SIT",
                "requestId", UUID.randomUUID().toString(), "seatId", 1));
        assertThat(receive(aStudy).path("code").asText()).isEqualTo("OK");
        Thread.sleep(300);
        aMsg.clear();

        // Guest B is currently studying in public school room
        UUID schoolRoom = study.ids().getFirst();
        var bSock = connect(guestB, null);
        var bJoin = listen(bSock, "/user/queue/join");
        assertThat(join(bSock, schoolRoom, bJoin).path("message").asText()).isEqualTo("OK");

        // Expire M1 strictly AFTER joins.join returns and BEFORE commitJoin executes
        Instant scheduledEndsAt = Instant.now().minusSeconds(3).truncatedTo(ChronoUnit.MICROS);
        AtomicBoolean expiredOnce = new AtomicBoolean(false);
        doAnswer(invocation -> {
            Object res = invocation.callRealMethod();
            if (expiredOnce.compareAndSet(false, true)) {
                db.update("update room_meetings set ends_at = ? where id = ?",
                        Timestamp.from(scheduledEndsAt), created.meetingId());
            }
            return res;
        }).when(joinRepoSpy).join(eq(created.roomId()), any(), anyString(), anyLong(), any(), anyBoolean(), anyString());

        try {
            bSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
            JsonNode bJoined = receive(bJoin);
            assertThat(bJoined.path("message").asText()).isEqualTo("OK");
            assertThat(bJoined.path("count").asInt()).isEqualTo(1);
            UUID m2Id = UUID.fromString(bJoined.path("meetingId").asText());
            assertThat(m2Id).isNotEqualTo(created.meetingId());
            assertThat(bJoined.path("meetingState").asText()).isEqualTo("ACTIVE");

            // A received ENDED(M1), was settled, removed from Redis, and did NOT receive B's M2 msg
            JsonNode aEnded = receive(aMeeting);
            assertThat(aEnded.path("type").asText()).isEqualTo("ENDED");
            assertThat(aEnded.path("meetingId").asText()).isEqualTo(created.meetingId().toString());
            assertThat(Instant.parse(aEnded.path("endedAt").asText())).isEqualTo(scheduledEndsAt);
            assertThat(db.queryForObject("select started_at from study_today where player_id = ?", Timestamp.class, owner.id())).isNull();
            assertThat(db.queryForObject("select focused_ms from study_today where player_id = ?", Long.class, owner.id())).isNotNull();
            assertThat(redis.opsForSet().members(KeyFactory.roomMembers(created.roomId()))).containsExactly(guestB.id().toString());
            assertThat(redis.opsForHash().get(KeyFactory.roomMeta(created.roomId()), "meetingId")).isEqualTo(m2Id.toString());
            assertThat(aMsg.poll(300, TimeUnit.MILLISECONDS)).isNull();
        } finally {
            Mockito.reset(joinRepoSpy);
        }

        // --- Part 2: Boundary + M2 DB insert failure still settles M1 AND preserves B's school room ---
        var created2 = createFriendRoom(owner, "경계실패복구방", 4, 4);
        var aSock2 = connect(owner, null);
        var aJoin2 = listen(aSock2, "/user/queue/join");
        aSock2.send("/app/room/" + created2.roomId() + "/join", Map.of());
        assertThat(receive(aJoin2).path("message").asText()).isEqualTo("OK");
        var aMeeting2 = listen(aSock2, "/topic/room/" + created2.roomId() + "/meeting");

        // Guest C sits & focuses in school room
        var cSock = connect(guestC, null);
        var cJoin = listen(cSock, "/user/queue/join");
        assertThat(join(cSock, schoolRoom, cJoin).path("message").asText()).isEqualTo("OK");
        var cMove = listen(cSock, "/user/queue/move-ack");
        var cStudy = listen(cSock, "/user/queue/study");
        cSock.send("/app/room/" + schoolRoom + "/move", Map.of("x", 1843.52, "y", 284, "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(cMove).path("ok").asBoolean()).isTrue();
        cSock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SIT",
                "requestId", UUID.randomUUID().toString(), "seatId", 1));
        assertThat(receive(cStudy).path("code").asText()).isEqualTo("OK");

        AtomicBoolean expiredOnce2 = new AtomicBoolean(false);
        doAnswer(invocation -> {
            Object res = invocation.callRealMethod();
            if (expiredOnce2.compareAndSet(false, true)) {
                db.update("update room_meetings set ends_at = ? where id = ?",
                        Timestamp.from(Instant.now().minusSeconds(3).truncatedTo(ChronoUnit.MICROS)), created2.meetingId());
            }
            return res;
        }).when(joinRepoSpy).join(eq(created2.roomId()), any(), anyString(), anyLong(), any(), anyBoolean(), anyString());
        doThrow(new QueryTimeoutException("simulated M2 insert failure"))
                .when(friendRepo).insertMeeting(any(), eq(created2.roomId()), any(), any());

        try {
            cSock.send("/app/room/" + created2.roomId() + "/join", Map.of("inviteToken", created2.inviteToken()));
            assertThat(receive(cJoin).path("message").asText()).isEqualTo("ERROR");

            // M1 was finalized (A received ENDED(M1)), room stayed RETAINED
            assertThat(receive(aMeeting2).path("type").asText()).isEqualTo("ENDED");
            assertThat(db.queryForObject("select count(*) from room_meetings where room_id = ? and ended_at is null",
                    Integer.class, created2.roomId())).isZero();

            // Guest C's school room seat & focus timer preserved!
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(guestC.id()))).isEqualTo(schoolRoom.toString());
            cSock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC",
                    "requestId", UUID.randomUUID().toString()));
            JsonNode cSynced = receive(cStudy);
            assertThat(cSynced.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(cSynced.at("/me/seatId").asInt()).isEqualTo(1);
        } finally {
            Mockito.reset(joinRepoSpy, friendRepo);
        }

        // --- Part 3: Returning-only join without invite across expiry boundary settles M1 and rejects M2 ---
        var created3 = createFriendRoom(owner, "복귀전용경계방", 4, 4);
        var aSock3 = connect(owner, null);
        var aJoin3 = listen(aSock3, "/user/queue/join");
        aSock3.send("/app/room/" + created3.roomId() + "/join", Map.of());
        assertThat(receive(aJoin3).path("message").asText()).isEqualTo("OK");
        var aMeeting3 = listen(aSock3, "/topic/room/" + created3.roomId() + "/meeting");

        // Guest B joins M1 with invite, then reconnects on a new socket WITHOUT invite (returningOnly)
        var bSock3First = connect(guestB, null);
        var bJoin3First = listen(bSock3First, "/user/queue/join");
        bSock3First.send("/app/room/" + created3.roomId() + "/join", Map.of("inviteToken", created3.inviteToken()));
        assertThat(receive(bJoin3First).path("message").asText()).isEqualTo("OK");

        var bSock3Second = connect(guestB, null);
        var bJoin3Second = listen(bSock3Second, "/user/queue/join");
        AtomicBoolean expiredOnce3 = new AtomicBoolean(false);
        doAnswer(invocation -> {
            Object res = invocation.callRealMethod();
            if (expiredOnce3.compareAndSet(false, true)) {
                db.update("update room_meetings set ends_at = ? where id = ?",
                        Timestamp.from(Instant.now().minusSeconds(3).truncatedTo(ChronoUnit.MICROS)), created3.meetingId());
            }
            return res;
        }).when(joinRepoSpy).join(eq(created3.roomId()), any(), anyString(), anyLong(), any(), eq(true), anyString());

        try {
            bSock3Second.send("/app/room/" + created3.roomId() + "/join", Map.of());
            assertThat(receive(bJoin3Second).path("message").asText()).isEqualTo("INVALID_INVITE");
            assertThat(receive(aMeeting3).path("type").asText()).isEqualTo("ENDED");
            assertThat(db.queryForObject("select count(*) from room_meetings where room_id = ? and ended_at is null",
                    Integer.class, created3.roomId())).isZero();
            assertThat(redis.hasKey(KeyFactory.roomMeta(created3.roomId()))).isFalse();
        } finally {
            Mockito.reset(joinRepoSpy);
        }
    }

    @Test
    void reconcileOrphanedFriendRoomsProtectsInFlightPendingAndCleansStalePending() throws Exception {
        Guest owner = issue();
        var created = createFriendRoom(owner, "보류정리테스트방", 4, 4);
        Instant endedAt = Instant.now().minusSeconds(10).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ends_at = ? where id = ?", Timestamp.from(endedAt), created.meetingId());
        assertThat(friendRooms.endMeetingIfDue(created.roomId())).isTrue();
        assertThat(redis.hasKey(KeyFactory.roomMeta(created.roomId()))).isFalse();

        // Simulate an in-flight PENDING runtime created just now for a RETAINED room
        var retainedRecord = friendRepo.findActiveById(created.roomId()).orElseThrow();
        friendRooms.ensureRuntime(retainedRecord);
        assertThat(redis.opsForHash().get(KeyFactory.roomMeta(created.roomId()), "meetingId")).isEqualTo("PENDING");

        // Within grace window (now): reconcile must NOT purge in-flight PENDING
        friendRooms.reconcileOrphanedFriendRooms(Instant.now());
        assertThat(redis.hasKey(KeyFactory.roomMeta(created.roomId()))).isTrue();

        // After grace window (now + 10s): stale PENDING is cleaned up
        friendRooms.reconcileOrphanedFriendRooms(Instant.now().plusSeconds(10));
        assertThat(redis.hasKey(KeyFactory.roomMeta(created.roomId()))).isFalse();
    }
}
