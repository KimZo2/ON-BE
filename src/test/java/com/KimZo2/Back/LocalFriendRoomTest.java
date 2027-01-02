package com.KimZo2.Back;

import com.KimZo2.Back.domain.friendroom.FriendRoomRepository;
import com.KimZo2.Back.domain.friendroom.InviteTokenCipher;
import com.KimZo2.Back.domain.room.dto.JoinResult.JoinStatus;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.roomparticipation.repository.JoinRepository;
import com.KimZo2.Back.domain.study.RoomLayout;
import com.KimZo2.Back.domain.study.RoomLayouts;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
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
class LocalFriendRoomTest extends LocalRoomFixture {
    @MockitoSpyBean FriendRoomRepository friendRepo;
    @MockitoSpyBean JoinRepository joinRepoSpy;
    @Autowired InviteTokenCipher cipher;
    @Autowired RoomLayouts layouts;
    @Value("${spring.data.redis.host}") String redisHost;
    @Value("${spring.data.redis.port}") int redisPort;

    private final List<UUID> friendRoomIds = new CopyOnWriteArrayList<>();

    @AfterEach
    void cleanFriendRooms() {
        Mockito.reset(friendRepo, joinRepoSpy);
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

    private record CreatedFriend(UUID roomId, String inviteToken, String layoutId, int maxParticipants, String name) {}

    private CreatedFriend createFriendRoom(Guest owner, String name, int max, Integer hours, String idempotencyKey) throws Exception {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("name", name);
        payload.put("maxParticipants", max);
        if (hours != null) payload.put("durationHours", hours);
        var req = post("/guest/rooms").cookie(owner.cookie())
                .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(payload));
        if (idempotencyKey != null) req.header("Idempotency-Key", idempotencyKey);
        var res = mvc.perform(req)
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.isSuccess").value(true))
                .andReturn().getResponse();
        JsonNode data = json.readTree(res.getContentAsByteArray()).path("data");
        UUID roomId = UUID.fromString(data.path("roomId").asText());
        if (!friendRoomIds.contains(roomId)) friendRoomIds.add(roomId);
        return new CreatedFriend(roomId, data.path("inviteToken").asText(),
                data.path("layoutId").asText(), data.path("maxParticipants").asInt(), data.path("name").asText());
    }

    @Test
    void createValidationIdempotencyCopyMineAndPublicIsolation() throws Exception {
        Guest owner = issue();
        Guest other = issue();

        // Auth & validation failures
        mvc.perform(post("/guest/rooms").header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "미인증", "maxParticipants", 4))))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/guest/rooms").cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "헤더누락", "maxParticipants", 4))))
                .andExpect(status().isForbidden());
        mvc.perform(post("/guest/rooms").cookie(owner.cookie()).header("Authorization", bearer())
                        .header("X-ON-Guest", "1").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "회원차단", "maxParticipants", 4))))
                .andExpect(status().isForbidden());
        mvc.perform(post("/guest/rooms").cookie(owner.cookie()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "   ", "maxParticipants", 4))))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("COMMON_001"));
        mvc.perform(post("/guest/rooms").cookie(owner.cookie()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "a".repeat(41), "maxParticipants", 4))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/guest/rooms").cookie(owner.cookie()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "정원초과", "maxParticipants", 13))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/guest/rooms").cookie(owner.cookie()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "시간오류", "maxParticipants", 4, "durationHours", 5))))
                .andExpect(status().isBadRequest());

        // Create with default 4h and idempotency key
        String idemKey = "req-" + UUID.randomUUID();
        var first = createFriendRoom(owner, "  감자다락  ", 6, null, idemKey);
        assertThat(first.name()).isEqualTo("감자다락");
        assertThat(first.layoutId()).isEqualTo("club-solo-v1-6");
        assertThat(first.inviteToken()).matches("[A-Za-z0-9_-]{43}");

        // Replay with same idempotency key returns identical room & token
        var replay = createFriendRoom(owner, "감자다락", 6, 4, idemKey);
        assertThat(replay.roomId()).isEqualTo(first.roomId());
        assertThat(replay.inviteToken()).isEqualTo(first.inviteToken());

        // Same idempotency key with different params -> 409
        mvc.perform(post("/guest/rooms").cookie(owner.cookie())
                        .header("X-ON-Guest", "1").header("Idempotency-Key", idemKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("name", "감자다락", "maxParticipants", 8, "durationHours", 4))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("ROOM_006"));

        // Duplicate room names are allowed for friend rooms
        var duplicateName = createFriendRoom(owner, "감자다락", 4, 8, null);
        assertThat(duplicateName.roomId()).isNotEqualTo(first.roomId());
        assertThat(duplicateName.layoutId()).isEqualTo("club-solo-v1-4");

        // Ciphertext stored in DB does not contain plaintext; no Redis TTL; isolated from public list
        String ciphertext = db.queryForObject(
                "select token_ciphertext from room_invites where room_id = ?", String.class, first.roomId());
        assertThat(ciphertext).startsWith("v1:").doesNotContain(first.inviteToken());
        assertThat(redis.getExpire(KeyFactory.roomMeta(first.roomId()))).isEqualTo(-1L);
        assertThat(redis.opsForZSet().score(KeyFactory.roomPublic(), first.roomId().toString())).isNull();
        mvc.perform(get("/room?page=1&size=6").cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rooms.length()").value(3));
        mvc.perform(get("/room?page=1&size=6").header("Authorization", bearer()))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(first.roomId().toString()))));

        // Copy invite: owner allowed, non-owner & member forbidden
        mvc.perform(post("/guest/rooms/" + first.roomId() + "/invite/copy")
                        .cookie(owner.cookie()).header("X-ON-Guest", "1"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.data.inviteToken").value(first.inviteToken()));
        mvc.perform(post("/guest/rooms/" + first.roomId() + "/invite/copy")
                        .cookie(other.cookie()).header("X-ON-Guest", "1"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/guest/rooms/" + first.roomId() + "/invite/copy")
                        .header("Authorization", bearer()).header("X-ON-Guest", "1"))
                .andExpect(status().isForbidden());

        // Mine list returns owned rooms without inviteToken
        var mineRes = mvc.perform(get("/guest/rooms/mine").cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andReturn().getResponse().getContentAsString();
        assertThat(mineRes).doesNotContain(first.inviteToken()).doesNotContain(duplicateName.inviteToken());
        mvc.perform(get("/guest/rooms/mine").cookie(other.cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void invitePreviewIsUnauthenticatedNonJoiningAndMinimal() throws Exception {
        Guest owner = issue();
        var created = createFriendRoom(owner, "미리보기방", 4, 6, null);
        Instant beforeLastSeen = db.queryForObject(
                "select last_seen_at from players where id = ?", Instant.class, owner.id());
        Integer sessionCountBefore = db.queryForObject("select count(*) from guest_sessions", Integer.class);

        var res = mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", created.inviteToken()))))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
                .andExpect(jsonPath("$.data.roomId").value(created.roomId().toString()))
                .andExpect(jsonPath("$.data.name").value("미리보기방"))
                .andExpect(jsonPath("$.data.maxParticipants").value(4))
                .andExpect(jsonPath("$.data.currentParticipants").value(0))
                .andExpect(jsonPath("$.data.full").value(false))
                .andExpect(jsonPath("$.data.layoutId").value("club-solo-v1-4"))
                .andExpect(jsonPath("$.data.durationHours").value(6))
                .andReturn().getResponse();
        String body = res.getContentAsString();
        assertThat(body).doesNotContain(owner.id().toString())
                .doesNotContain(owner.nickname())
                .doesNotContain(created.inviteToken());

        // No session created, no last_seen_at mutation, no Redis membership created
        assertThat(db.queryForObject("select count(*) from guest_sessions", Integer.class)).isEqualTo(sessionCountBefore);
        assertThat(db.queryForObject("select last_seen_at from players where id = ?", Instant.class, owner.id()))
                .isEqualTo(beforeLastSeen);
        assertThat(redis.opsForSet().size(KeyFactory.roomMembers(created.roomId()))).isZero();

        // Invalid or malformed token -> uniform 404 INVITE_INVALID
        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", "invalid"))))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("INVITE_INVALID"));
        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", cipher.generateToken()))))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("INVITE_INVALID"));
    }

    @Test
    void ownerJoinInvitedJoinGraceReconnectInviteRotationAndMemberRejection() throws Exception {
        Guest owner = issue();
        Guest guestB = issue();
        Guest guestC = issue();
        var created = createFriendRoom(owner, "초대방", 4, 4, null);
        RoomLayout layout = layouts.require(created.layoutId());

        // Non-owner without invite -> INVALID_INVITE
        var bSock = connect(guestB, null);
        var bJoin = listen(bSock, "/user/queue/join");
        bSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(bJoin).path("message").asText()).isEqualTo("INVALID_INVITE");

        // Non-owner with wrong invite -> INVALID_INVITE
        bSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", cipher.generateToken()));
        assertThat(receive(bJoin).path("message").asText()).isEqualTo("INVALID_INVITE");

        // Non-owner with valid invite succeeds even when owner is absent!
        bSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
        var bOk = receive(bJoin);
        assertThat(bOk.path("message").asText()).isEqualTo("OK");
        assertThat(bOk.path("roomKind").asText()).isEqualTo("FRIEND_SOLO");
        assertThat(bOk.path("layoutId").asText()).isEqualTo("club-solo-v1-4");
        assertThat(bOk.path("maxParticipants").asInt()).isEqualTo(4);
        assertThat(bOk.path("name").asText()).isEqualTo("초대방");
        assertThat(bOk.path("meetingEndsAt").asText()).isNotBlank();

        // Spawn coordinates match FE manifest
        var bSnap = listen(bSock, "/user/queue/pos-snapshot");
        bSock.send("/app/room/" + created.roomId() + "/sync", Map.of());
        var snap = receive(bSnap);
        assertThat(snap.at("/positions/0/x").asDouble()).isEqualTo(layout.spawnX());
        assertThat(snap.at("/positions/0/y").asDouble()).isEqualTo(layout.spawnY());

        // Owner joins WITHOUT inviteToken using verified ownership
        var oSock = connect(owner, null);
        var oJoin = listen(oSock, "/user/queue/join");
        oSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        var oOk = receive(oJoin);
        assertThat(oOk.path("message").asText()).isEqualTo("OK");
        assertThat(oOk.path("count").asInt()).isEqualTo(2);

        // Member JWT cannot join friend room
        var memberSock = connect(null, bearer());
        var memberJoin = listen(memberSock, "/user/queue/join");
        memberSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
        assertThat(receive(memberJoin).path("message").asText()).isEqualTo("CLOSED_OR_NOT_FOUND");

        // Disconnect guestB -> enters 60s grace -> reconnect WITHOUT token succeeds (ALREADY)
        bSock.disconnect();
        await().until(() -> redis.opsForZSet().score(KeyFactory.roomMeta(created.roomId()) + ":grace", guestB.id().toString()) != null);
        var bReconnected = connect(guestB, null);
        var bReJoin = listen(bReconnected, "/user/queue/join");
        bReconnected.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(bReJoin).path("message").asText()).isEqualTo("ALREADY");

        // Simulate invite rotation: revoke old token, insert new token
        String rotatedToken = cipher.generateToken();
        db.update("update room_invites set revoked_at = now() where room_id = ? and revoked_at is null", created.roomId());
        db.update("insert into room_invites (id, room_id, token_hash, token_ciphertext) values (?, ?, ?, ?)",
                UUID.randomUUID(), created.roomId(), cipher.hashToken(rotatedToken), cipher.encrypt(created.roomId(), rotatedToken));

        // Outsider C with old token -> INVALID_INVITE; with new token -> OK
        var cSock = connect(guestC, null);
        var cJoin = listen(cSock, "/user/queue/join");
        cSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
        assertThat(receive(cJoin).path("message").asText()).isEqualTo("INVALID_INVITE");
        cSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", rotatedToken));
        assertThat(receive(cJoin).path("message").asText()).isEqualTo("OK");

        // Guest B explicitly leaves -> can no longer re-enter without token
        bReconnected.send("/app/room/" + created.roomId() + "/leave", Map.of());
        await().until(() -> !redis.opsForSet().isMember(KeyFactory.roomMembers(created.roomId()), guestB.id().toString()));
        bReconnected.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(bReJoin).path("message").asText()).isEqualTo("INVALID_INVITE");
    }

    @Test
    void failedRoomSwitchPreservesPreviousRoomSeatAndTimerOnSameAndNewSocket() throws Exception {
        Guest switcher = issue();
        Guest filler1 = issue();
        Guest filler2 = issue();
        UUID schoolRoom = study.ids().getFirst();
        var fullFriend = createFriendRoom(filler1, "만석방", 2, 4, null);

        // Fill friend room to 2/2
        var f1 = connect(filler1, null);
        var f1Join = listen(f1, "/user/queue/join");
        f1.send("/app/room/" + fullFriend.roomId() + "/join", Map.of());
        assertThat(receive(f1Join).path("message").asText()).isEqualTo("OK");
        var f2 = connect(filler2, null);
        var f2Join = listen(f2, "/user/queue/join");
        f2.send("/app/room/" + fullFriend.roomId() + "/join", Map.of("inviteToken", fullFriend.inviteToken()));
        assertThat(receive(f2Join).path("message").asText()).isEqualTo("OK");

        // Switcher enters school room, moves near seat 1, sits and starts focus timer
        var sock = connect(switcher, null);
        var joinQ = listen(sock, "/user/queue/join");
        assertThat(join(sock, schoolRoom, joinQ).path("message").asText()).isEqualTo("OK");
        var moveAck = listen(sock, "/user/queue/move-ack");
        var studyQ = listen(sock, "/user/queue/study");
        sock.send("/app/room/" + schoolRoom + "/move", Map.of("x", 1843.52, "y", 284, "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(moveAck).path("ok").asBoolean()).isTrue();
        sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        assertThat(receive(studyQ).path("code").asText()).isEqualTo("OK");

        // 1) Same-socket switch to FULL friend room -> FULL, previous room/seat/timer preserved!
        sock.send("/app/room/" + fullFriend.roomId() + "/join", Map.of("inviteToken", fullFriend.inviteToken()));
        assertThat(receive(joinQ).path("message").asText()).isEqualTo("FULL");
        assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom.toString());
        sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
        var afterFull = receive(studyQ);
        assertThat(afterFull.at("/me/state").asText()).isEqualTo("FOCUS");
        assertThat(afterFull.at("/me/seatId").asInt()).isEqualTo(1);

        // 2) Same-socket switch with INVALID_INVITE -> INVALID_INVITE, previous room/seat/timer preserved!
        sock.send("/app/room/" + fullFriend.roomId() + "/join", Map.of("inviteToken", cipher.generateToken()));
        assertThat(receive(joinQ).path("message").asText()).isEqualTo("INVALID_INVITE");
        sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
        assertThat(receive(studyQ).at("/me/state").asText()).isEqualTo("FOCUS");

        // 3) New-socket (new tab) switch to FULL room -> FULL, old socket & seat preserved!
        var newTab = connect(switcher, null);
        var newTabJoin = listen(newTab, "/user/queue/join");
        newTab.send("/app/room/" + fullFriend.roomId() + "/join", Map.of("inviteToken", fullFriend.inviteToken()));
        assertThat(receive(newTabJoin).path("message").asText()).isEqualTo("FULL");
        assertThat(sock.isConnected()).isTrue();
        sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
        assertThat(receive(studyQ).at("/me/seatId").asInt()).isEqualTo(1);

        // 4) Free one slot in friend room, then single-socket switch succeeds and cleanly detaches school room!
        f2.send("/app/room/" + fullFriend.roomId() + "/leave", Map.of());
        await().until(() -> !redis.opsForSet().isMember(KeyFactory.roomMembers(fullFriend.roomId()), filler2.id().toString()));
        sock.send("/app/room/" + fullFriend.roomId() + "/join", Map.of("inviteToken", fullFriend.inviteToken()));
        assertThat(receive(joinQ).path("message").asText()).isEqualTo("OK");
        assertThat(sock.isConnected()).isTrue();
        assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(fullFriend.roomId().toString());
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(schoolRoom), switcher.id().toString())).isFalse();
    }

    @Test
    void friendRoomBoundsSeatProximityConcurrencyAndRedisRecovery() throws Exception {
        Guest owner = issue();
        Guest guestB = issue();
        Guest guestC = issue();
        var created = createFriendRoom(owner, "개인석2인", 2, 4, null);
        RoomLayout layout = layouts.require("club-solo-v1-2");
        RoomLayout.SeatPoint seat1 = layout.seats().get(1);

        // Redis recovery: delete Redis metadata hash before anyone joins -> preview & join recover from DB
        redis.delete(KeyFactory.roomMeta(created.roomId()));
        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", created.inviteToken()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentParticipants").value(0));

        // Owner joins -> Redis metadata restored
        var oSock = connect(owner, null);
        var oJoin = listen(oSock, "/user/queue/join");
        oSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(oJoin).path("message").asText()).isEqualTo("OK");

        // Concurrent last-slot race between guestB and guestC (room capacity = 2, 1 slot left)
        var bSock = connect(guestB, null);
        var cSock = connect(guestC, null);
        var bJoin = listen(bSock, "/user/queue/join");
        var cJoin = listen(cSock, "/user/queue/join");
        var barrier = new CyclicBarrier(2);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> fb = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                bSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
                return receive(bJoin).path("message").asText();
            });
            Future<String> fc = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                cSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
                return receive(cJoin).path("message").asText();
            });
            assertThat(List.of(fb.get(5, TimeUnit.SECONDS), fc.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("OK", "FULL");
        }
        StompSession secondSock = redis.opsForSet().isMember(KeyFactory.roomMembers(created.roomId()), guestB.id().toString())
                ? bSock : cSock;

        // Movement bounds use manifest width (1888) instead of school 3120
        var oMove = listen(oSock, "/user/queue/move-ack");
        oSock.send("/app/room/" + created.roomId() + "/move", Map.of("x", layout.width() + 10, "y", 500, "seq", 1,
                "direction", "right", "isMoving", false, "jumping", false));
        assertThat(receive(oMove).path("code").asText()).isEqualTo("OUT_OF_BOUNDS");

        // Move both users within seat 1 access range without overlapping each other
        oSock.send("/app/room/" + created.roomId() + "/move", Map.of("x", seat1.accessX(), "y", seat1.accessY(), "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(oMove).path("ok").asBoolean()).isTrue();
        var sMove = listen(secondSock, "/user/queue/move-ack");
        secondSock.send("/app/room/" + created.roomId() + "/move", Map.of("x", seat1.accessX() + 40, "y", seat1.accessY(), "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(sMove).path("ok").asBoolean()).isTrue();

        // Seat ID > capacity (3 > 2) -> INVALID
        var oStudy = listen(oSock, "/user/queue/study");
        var sStudy = listen(secondSock, "/user/queue/study");
        oSock.send("/app/room/" + created.roomId() + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 3));
        assertThat(receive(oStudy).path("code").asText()).isEqualTo("INVALID");

        // Concurrent SIT on seat 1 -> exactly one OK and one TAKEN
        var sitBarrier = new CyclicBarrier(2);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> r1 = exec.submit(() -> {
                sitBarrier.await(2, TimeUnit.SECONDS);
                oSock.send("/app/room/" + created.roomId() + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
                return receive(oStudy).path("code").asText();
            });
            Future<String> r2 = exec.submit(() -> {
                sitBarrier.await(2, TimeUnit.SECONDS);
                secondSock.send("/app/room/" + created.roomId() + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
                return receive(sStudy).path("code").asText();
            });
            assertThat(List.of(r1.get(5, TimeUnit.SECONDS), r2.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("OK", "TAKEN");
        }
    }

    @Test
    void ownerDeletionSetsOwnerNullWhilePreservingRoomAndInviteAndRedactsToString() throws Exception {
        Guest owner = issue();
        Guest invited = issue();
        var created = createFriendRoom(owner, "방장삭제유지", 4, 4, null);

        // DTO toString must never leak raw inviteToken
        var enterDto = new com.KimZo2.Back.domain.roomparticipation.dto.RoomEnterDTO();
        enterDto.setInviteToken(created.inviteToken());
        enterDto.setPassword("secret-pass");
        assertThat(enterDto.toString()).doesNotContain(created.inviteToken()).doesNotContain("secret-pass");
        assertThat(new com.KimZo2.Back.domain.friendroom.FriendRoomService.PreviewRequest(created.inviteToken()).toString())
                .doesNotContain(created.inviteToken());
        assertThat(new com.KimZo2.Back.domain.friendroom.FriendRoomService.CopyInviteResponse(created.roomId(), created.inviteToken()).toString())
                .doesNotContain(created.inviteToken());

        // Delete owner player (simulating 30-day inactive guest cleanup)
        db.update("delete from guest_sessions where player_id = ?", owner.id());
        db.update("delete from players where id = ? and member_id is null", owner.id());
        UUID ownerAfter = db.queryForObject("select owner_player_id from rooms where id = ?", UUID.class, created.roomId());
        assertThat(ownerAfter).isNull();

        // Invited guest can still preview and join the room
        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", created.inviteToken()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roomId").value(created.roomId().toString()));
        var sock = connect(invited, null);
        var joinQ = listen(sock, "/user/queue/join");
        sock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
        assertThat(receive(joinQ).path("message").asText()).isEqualTo("OK");

        // Malformed JSON on preview returns 400 COMMON_001
        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"inviteToken\":"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
    }

    @Test
    void tokenlessReturnRejectsExpiredSeenExpiredGraceAndAllowsGraceAndHandoverAfterInviteRotation() throws Exception {
        Guest owner = issue();
        Guest guestB = issue();
        var created = createFriendRoom(owner, "복귀경계방", 4, 4, null);

        // Unauthorized join must not recreate Redis metadata if absent
        redis.delete(KeyFactory.roomMeta(created.roomId()));
        var unauthSock = connect(guestB, null);
        var unauthJoin = listen(unauthSock, "/user/queue/join");
        unauthSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(unauthJoin).path("message").asText()).isEqualTo("INVALID_INVITE");
        assertThat(redis.hasKey(KeyFactory.roomMeta(created.roomId()))).isFalse();

        // Guest B joins with valid invite token
        var bSock = connect(guestB, null);
        var bJoin = listen(bSock, "/user/queue/join");
        bSock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
        assertThat(receive(bJoin).path("message").asText()).isEqualTo("OK");

        // (a) Simulate abnormal disconnect: sessions & users:{uid}:rooms remain, but seen expired (> 120s)
        long expiredSeen = System.currentTimeMillis() - 125_000L;
        redis.opsForZSet().add(KeyFactory.roomSeen(created.roomId()), guestB.id().toString(), expiredSeen);
        assertThat(redis.opsForHash().hasKey(KeyFactory.roomSessions(created.roomId()), guestB.id().toString())).isTrue();
        assertThat(redis.opsForValue().get(KeyFactory.userRoom(guestB.id()))).isEqualTo(created.roomId().toString());

        var bRetrySock = connect(guestB, null);
        var bRetryJoin = listen(bRetrySock, "/user/queue/join");
        bRetrySock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(bRetryJoin).path("message").asText()).isEqualTo("INVALID_INVITE");

        // Verify atomic Lua guard directly against TOCTOU when seen is expired
        RoomPrincipal principalB = new RoomPrincipal(guestB.id(), guestB.nickname(), 1, true, Instant.now().plusSeconds(3600));
        var atomicExpiredSeen = joins.join(created.roomId(), principalB, "toctou-seen-sid", System.currentTimeMillis(), null, true);
        assertThat(atomicExpiredSeen.status()).isEqualTo(JoinStatus.INVALID_INVITE);
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(created.roomId()), guestB.id().toString())).isFalse();

        // Re-join Guest B with valid invite token
        bRetrySock.send("/app/room/" + created.roomId() + "/join", Map.of("inviteToken", created.inviteToken()));
        assertThat(receive(bRetryJoin).path("message").asText()).isEqualTo("OK");

        // Rotate invite token in DB (revoke old token, activate new token)
        String rotatedToken = cipher.generateToken();
        db.update("update room_invites set revoked_at = now() where room_id = ? and revoked_at is null", created.roomId());
        db.update("insert into room_invites (id, room_id, token_hash, token_ciphertext) values (?, ?, ?, ?)",
                UUID.randomUUID(), created.roomId(), cipher.hashToken(rotatedToken), cipher.encrypt(created.roomId(), rotatedToken));

        // (c-1) After invite rotation, active existing participant can hand over to a new tab WITHOUT token
        var bNewTab = connect(guestB, null);
        var bNewTabJoin = listen(bNewTab, "/user/queue/join");
        bNewTab.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(bNewTabJoin).path("message").asText()).isEqualTo("ALREADY");
        await().until(() -> !bRetrySock.isConnected());

        // (c-2) After invite rotation, existing participant who disconnects can reconnect within 60s grace WITHOUT token
        bNewTab.disconnect();
        await().until(() -> redis.opsForZSet().score(KeyFactory.roomMeta(created.roomId()) + ":grace", guestB.id().toString()) != null);
        var bGraceSock = connect(guestB, null);
        var bGraceJoin = listen(bGraceSock, "/user/queue/join");
        bGraceSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(bGraceJoin).path("message").asText()).isEqualTo("ALREADY");

        // (b & c-3) After 60s grace expires, tokenless reconnect is rejected (both via STOMP and atomic Lua TOCTOU check)
        bGraceSock.disconnect();
        await().until(() -> redis.opsForZSet().score(KeyFactory.roomMeta(created.roomId()) + ":grace", guestB.id().toString()) != null);
        redis.opsForZSet().add(KeyFactory.roomMeta(created.roomId()) + ":grace", guestB.id().toString(), System.currentTimeMillis() - 1_000L);

        var bExpiredGraceSock = connect(guestB, null);
        var bExpiredGraceJoin = listen(bExpiredGraceSock, "/user/queue/join");
        bExpiredGraceSock.send("/app/room/" + created.roomId() + "/join", Map.of());
        assertThat(receive(bExpiredGraceJoin).path("message").asText()).isEqualTo("INVALID_INVITE");

        var atomicExpiredGrace = joins.join(created.roomId(), principalB, "toctou-grace-sid", System.currentTimeMillis(), null, true);
        assertThat(atomicExpiredGrace.status()).isEqualTo(JoinStatus.INVALID_INVITE);
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(created.roomId()), guestB.id().toString())).isFalse();
    }

    @Test
    void roomSwitchFailureFromDataAccessExceptionPreservesPreviousRoomSeatTimerAndSocket() throws Exception {
        Guest switcher = issue();
        Guest owner = issue();
        UUID schoolRoom = study.ids().getFirst();
        var targetRoom = createFriendRoom(owner, "장애전환대상방", 4, 4, null);

        // Switcher enters school room, moves near seat 1, sits and starts focus timer
        var sock = connect(switcher, null);
        var joinQ = listen(sock, "/user/queue/join");
        assertThat(join(sock, schoolRoom, joinQ).path("message").asText()).isEqualTo("OK");
        var moveAck = listen(sock, "/user/queue/move-ack");
        var studyQ = listen(sock, "/user/queue/study");
        sock.send("/app/room/" + schoolRoom + "/move", Map.of("x", 1843.52, "y", 284, "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(moveAck).path("ok").asBoolean()).isTrue();
        sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        assertThat(receive(studyQ).path("code").asText()).isEqualTo("OK");

        // 1) Simulate Redis DataAccessException in JoinRepository.join during room switch (same socket & new socket)
        doThrow(new QueryTimeoutException("simulated redis timeout"))
                .when(joinRepoSpy).join(eq(targetRoom.roomId()), any(), anyString(), anyLong(), any(), anyBoolean(), anyString());
        try {
            sock.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
            assertThat(receive(joinQ).path("message").asText()).isEqualTo("ERROR");
            assertThat(sock.isConnected()).isTrue();
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom.toString());
            sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            var syncAfterRedisErr = receive(studyQ);
            assertThat(syncAfterRedisErr.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(syncAfterRedisErr.at("/me/seatId").asInt()).isEqualTo(1);

            var newTab = connect(switcher, null);
            var newTabJoin = listen(newTab, "/user/queue/join");
            newTab.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
            assertThat(receive(newTabJoin).path("message").asText()).isEqualTo("ERROR");
            assertThat(sock.isConnected()).isTrue();
            sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            assertThat(receive(studyQ).at("/me/seatId").asInt()).isEqualTo(1);
        } finally {
            Mockito.reset(joinRepoSpy);
        }

        // 2) Simulate DB DataAccessException in FriendRoomRepository.findActiveById during room switch
        doThrow(new QueryTimeoutException("simulated db timeout"))
                .when(friendRepo).findActiveById(eq(targetRoom.roomId()));
        try {
            sock.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
            assertThat(receive(joinQ).path("message").asText()).isEqualTo("ERROR");
            assertThat(sock.isConnected()).isTrue();
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom.toString());
            sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            var syncAfterDbErr = receive(studyQ);
            assertThat(syncAfterDbErr.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(syncAfterDbErr.at("/me/seatId").asInt()).isEqualTo(1);
        } finally {
            Mockito.reset(friendRepo);
            if (sock.isConnected()) {
                sock.send("/app/room/" + schoolRoom + "/leave", Map.of());
                await().until(() -> !redis.opsForSet().isMember(KeyFactory.roomMembers(schoolRoom), switcher.id().toString()));
            }
        }
    }

    @Test
    void multipleFriendRoomsAreIsolatedAndSupportConcurrentMovementAndStudy() throws Exception {
        Guest guestA = issue();
        Guest guestB = issue();
        var roomA = createFriendRoom(guestA, "격리방A", 4, 4, null);
        var roomB = createFriendRoom(guestB, "격리방B", 4, 4, null);
        RoomLayout layout = layouts.require("club-solo-v1-4");
        RoomLayout.SeatPoint seat1 = layout.seats().get(1);

        var sockA = connect(guestA, null);
        var joinA = listen(sockA, "/user/queue/join");
        sockA.send("/app/room/" + roomA.roomId() + "/join", Map.of());
        assertThat(receive(joinA).path("message").asText()).isEqualTo("OK");

        var sockB = connect(guestB, null);
        var joinB = listen(sockB, "/user/queue/join");
        sockB.send("/app/room/" + roomB.roomId() + "/join", Map.of());
        assertThat(receive(joinB).path("message").asText()).isEqualTo("OK");

        // Room A participant cannot subscribe to Room B topics or issue move/study/tokenless join to Room B
        var crossPos = listen(sockA, "/topic/room/" + roomB.roomId() + "/pos");
        var crossStudy = listen(sockA, "/topic/room/" + roomB.roomId() + "/study");
        sockA.send("/app/room/" + roomB.roomId() + "/move", Map.of("x", seat1.accessX(), "y", seat1.accessY(), "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        sockA.send("/app/room/" + roomB.roomId() + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        sockA.send("/app/room/" + roomB.roomId() + "/join", Map.of());
        assertThat(receive(joinA).path("message").asText()).isEqualTo("INVALID_INVITE");
        assertThat(redis.opsForHash().hasKey(KeyFactory.roomPos(roomB.roomId()), guestA.id().toString())).isFalse();

        // Concurrent move and SIT on seatId=1 in both rooms simultaneously -> both succeed independently
        var moveA = listen(sockA, "/user/queue/move-ack");
        var moveB = listen(sockB, "/user/queue/move-ack");
        var studyA = listen(sockA, "/user/queue/study");
        var studyB = listen(sockB, "/user/queue/study");
        var barrier = new CyclicBarrier(2);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> fa = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                sockA.send("/app/room/" + roomA.roomId() + "/move", Map.of("x", seat1.accessX(), "y", seat1.accessY(), "seq", 1,
                        "direction", "up", "isMoving", false, "jumping", false));
                assertThat(receive(moveA).path("ok").asBoolean()).isTrue();
                sockA.send("/app/room/" + roomA.roomId() + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
                return receive(studyA).path("code").asText();
            });
            Future<String> fb = exec.submit(() -> {
                barrier.await(2, TimeUnit.SECONDS);
                sockB.send("/app/room/" + roomB.roomId() + "/move", Map.of("x", seat1.accessX(), "y", seat1.accessY(), "seq", 1,
                        "direction", "up", "isMoving", false, "jumping", false));
                assertThat(receive(moveB).path("ok").asBoolean()).isTrue();
                sockB.send("/app/room/" + roomB.roomId() + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
                return receive(studyB).path("code").asText();
            });
            assertThat(List.of(fa.get(5, TimeUnit.SECONDS), fb.get(5, TimeUnit.SECONDS))).containsExactly("OK", "OK");
        }

        // Room A state transition (PAUSE -> PAUSED) does not affect Room B (FOCUS), and Room B topics never leak to Room A
        sockA.send("/app/room/" + roomA.roomId() + "/study", Map.of("action", "PAUSE", "requestId", UUID.randomUUID().toString()));
        assertThat(receive(studyA).at("/me/state").asText()).isEqualTo("PAUSED");
        sockB.send("/app/room/" + roomB.roomId() + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
        var syncB = receive(studyB);
        assertThat(syncB.at("/me/state").asText()).isEqualTo("FOCUS");
        assertThat(syncB.at("/me/seatId").asInt()).isEqualTo(1);
        assertThat(crossPos.poll(300, TimeUnit.MILLISECONDS)).isNull();
        assertThat(crossStudy.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void createHandlesDbPartialFailureRollbackRedisPublishFailureRecoveryAndConcurrentIdempotencyRace() throws Exception {
        Guest owner = issue();

        // 1) DB partial failure rollback inside transaction: insert rooms row then fail -> rolled back completely
        String rollbackName = "부분실패롤백-" + UUID.randomUUID().toString().substring(0, 8);
        doAnswer(inv -> {
            UUID roomId = inv.getArgument(0);
            String name = inv.getArgument(1);
            int max = inv.getArgument(2);
            String layoutId = inv.getArgument(3);
            int defaultMin = inv.getArgument(4);
            UUID ownerId = inv.getArgument(5);
            Instant now = inv.getArgument(6);
            String idem = inv.getArgument(7);
            db.update("""
                    INSERT INTO rooms (id, name, max_participants, is_private, room_time, current_participants,
                                       room_type, creator_id, status, created_at, access_mode, owner_player_id,
                                       layout_id, default_minutes, idempotency_key)
                    VALUES (?, ?, ?, true, 0, 0, 1, NULL, true, ?, ?, ?, ?, ?, ?)
                    """, roomId, name, max, Timestamp.from(now), FriendRoomRepository.ACCESS_MODE_FRIEND_INVITE,
                    ownerId, layoutId, defaultMin, idem);
            throw new DataIntegrityViolationException("simulated partial failure on room_invites");
        }).when(friendRepo).insertFriendRoom(any(), eq(rollbackName), anyInt(), anyString(), anyInt(),
                any(), any(), any(), any(), anyString(), anyString(), any(), any());
        try {
            mvc.perform(post("/guest/rooms").cookie(owner.cookie())
                            .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("name", rollbackName, "maxParticipants", 4))))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.error.code").value("ROOM_003"));
            assertThat(db.queryForObject("select count(*) from rooms where name = ?", Integer.class, rollbackName)).isZero();
        } finally {
            Mockito.reset(friendRepo);
        }

        // 2) DB commit succeeds, initial Redis publish fails -> create still succeeds, preview & join recover lazily
        doThrow(new QueryTimeoutException("simulated initial redis publish failure"))
                .when(friendRepo).findActiveById(any());
        CreatedFriend redisFailRoom;
        try {
            redisFailRoom = createFriendRoom(owner, "레디스발행실패복구", 4, 4, null);
            assertThat(redis.hasKey(KeyFactory.roomMeta(redisFailRoom.roomId()))).isFalse();
        } finally {
            Mockito.reset(friendRepo);
        }
        mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", redisFailRoom.inviteToken()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentParticipants").value(0))
                .andExpect(jsonPath("$.data.full").value(false));
        var recoverSock = connect(owner, null);
        var recoverJoin = listen(recoverSock, "/user/queue/join");
        recoverSock.send("/app/room/" + redisFailRoom.roomId() + "/join", Map.of());
        assertThat(receive(recoverJoin).path("message").asText()).isEqualTo("OK");
        assertThat(redis.hasKey(KeyFactory.roomMeta(redisFailRoom.roomId()))).isTrue();

        // 3) Concurrent identical Idempotency-Key race -> single room created, identical roomId & inviteToken
        String raceKey = "race-" + UUID.randomUUID();
        var barrier = new CyclicBarrier(4);
        List<CreatedFriend> raceResults;
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<CreatedFriend>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(exec.submit(() -> {
                    barrier.await(2, TimeUnit.SECONDS);
                    return createFriendRoom(owner, "동시멱등방", 6, 4, raceKey);
                }));
            }
            raceResults = new ArrayList<>();
            for (Future<CreatedFriend> f : futures) {
                raceResults.add(f.get(5, TimeUnit.SECONDS));
            }
        }
        UUID raceRoomId = raceResults.getFirst().roomId();
        String raceToken = raceResults.getFirst().inviteToken();
        assertThat(raceResults).allSatisfy(r -> {
            assertThat(r.roomId()).isEqualTo(raceRoomId);
            assertThat(r.inviteToken()).isEqualTo(raceToken);
        });
        assertThat(db.queryForObject(
                "select count(*) from rooms where owner_player_id = ? and idempotency_key = ?",
                Integer.class, owner.id(), raceKey)).isEqualTo(1);

        // 4) Deterministic DataIntegrityViolationException catch-and-replay path
        AtomicBoolean firstLookup = new AtomicBoolean(true);
        doAnswer(inv -> firstLookup.getAndSet(false) ? Optional.empty() : inv.callRealMethod())
                .when(friendRepo).findByOwnerAndIdempotencyKey(eq(owner.id()), eq(raceKey));
        try {
            var replayed = createFriendRoom(owner, "동시멱등방", 6, 4, raceKey);
            assertThat(replayed.roomId()).isEqualTo(raceRoomId);
            assertThat(replayed.inviteToken()).isEqualTo(raceToken);
        } finally {
            Mockito.reset(friendRepo);
        }
    }

    @Test
    void publicSchoolRoomMaintainsSchoolPublicV1ContractAndStudyFlow() throws Exception {
        assertThat(layouts.find("school-public-v1")).isPresent();
        assertThat(layouts.find("public-hall-40-v1")).isEmpty();

        Guest guest = issue();
        UUID schoolRoom = study.ids().getFirst();
        var sock = connect(guest, null);
        var joinQ = listen(sock, "/user/queue/join");
        sock.send("/app/room/" + schoolRoom + "/join", Map.of());
        var joined = receive(joinQ);
        assertThat(joined.path("message").asText()).isEqualTo("OK");
        assertThat(joined.path("roomKind").asText()).isEqualTo("PUBLIC_SCHOOL");
        assertThat(joined.path("layoutId").asText()).isEqualTo("school-public-v1");
        assertThat(joined.path("maxParticipants").asInt()).isEqualTo(40);
        assertThat(joined.path("meetingEndsAt").isMissingNode() || joined.path("meetingEndsAt").isNull()).isTrue();
        assertThat(joined.path("name").asText()).isNotBlank();

        // Re-join returns ALREADY with identical public school layout metadata
        sock.send("/app/room/" + schoolRoom + "/join", Map.of());
        var rejoined = receive(joinQ);
        assertThat(rejoined.path("message").asText()).isEqualTo("ALREADY");
        assertThat(rejoined.path("roomKind").asText()).isEqualTo("PUBLIC_SCHOOL");
        assertThat(rejoined.path("layoutId").asText()).isEqualTo("school-public-v1");
        assertThat(rejoined.path("maxParticipants").asInt()).isEqualTo(40);

        // Move to school-public-v1 desk 1 and start focus
        var moveQ = listen(sock, "/user/queue/move-ack");
        var studyQ = listen(sock, "/user/queue/study");
        sock.send("/app/room/" + schoolRoom + "/move", Map.of("x", 1843.52, "y", 284.0, "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(moveQ).path("ok").asBoolean()).isTrue();
        sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        var sat = receive(studyQ);
        assertThat(sat.path("code").asText()).isEqualTo("OK");
        assertThat(sat.at("/me/state").asText()).isEqualTo("FOCUS");
        assertThat(sat.at("/me/seatId").asInt()).isEqualTo(1);
        sock.send("/app/room/" + schoolRoom + "/leave", Map.of());
        await().until(() -> !redis.opsForSet().isMember(KeyFactory.roomMembers(schoolRoom), guest.id().toString()));
    }

    private String rawRedisCommand(String... args) throws Exception {
        try (Socket s = new Socket(redisHost, redisPort)) {
            s.setSoTimeout(10000);
            StringBuilder sb = new StringBuilder();
            sb.append('*').append(args.length).append("\r\n");
            for (String arg : args) {
                byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
                sb.append('$').append(bytes.length).append("\r\n").append(arg).append("\r\n");
            }
            OutputStream out = s.getOutputStream();
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            return reader.readLine();
        }
    }

    @Test
    void realRedisPauseAndUnpausePreservesPreviousRoomSocketSeatAndClock() throws Exception {
        Guest owner = issue();
        Guest switcher = issue();
        var targetRoom = createFriendRoom(owner, "레디스일시중지전환방", 4, 4, null);
        UUID schoolRoom = study.ids().getFirst();

        // Switcher joins public school room, sits on desk 1, and starts focus clock
        var sock = connect(switcher, null);
        var joinQ = listen(sock, "/user/queue/join");
        sock.send("/app/room/" + schoolRoom + "/join", Map.of());
        assertThat(receive(joinQ).path("message").asText()).isEqualTo("OK");

        var moveQ = listen(sock, "/user/queue/move-ack");
        var studyQ = listen(sock, "/user/queue/study");
        sock.send("/app/room/" + schoolRoom + "/move", Map.of("x", 1843.52, "y", 284.0, "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(moveQ).path("ok").asBoolean()).isTrue();
        sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        var sat = receive(studyQ);
        assertThat(sat.path("code").asText()).isEqualTo("OK");
        assertThat(sat.at("/me/state").asText()).isEqualTo("FOCUS");
        long initialRoomMs = sat.at("/me/roomMs").asLong();

        try {
            // 1) Single-socket switch during REAL Redis CLIENT PAUSE: client times out, server times out with ERROR,
            //    existing socket ping during pause does not disconnect it, and unpause preserves room/seat/clock.
            assertThat(rawRedisCommand("CLIENT", "PAUSE", "3200", "ALL")).startsWith("+OK");
            try {
                sock.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
                // Client-side timeout (800ms) fires before server Redis timeout
                assertThat(joinQ.poll(800, TimeUnit.MILLISECONDS)).isNull();
                // Heartbeat on existing room during Redis pause must NOT drop the existing socket
                sock.send("/app/room/" + schoolRoom + "/ping", Map.of());
                // Server Redis command timeout (~2.5s) returns ERROR
                JsonNode errReply = joinQ.poll(4, TimeUnit.SECONDS);
                assertThat(errReply).isNotNull();
                assertThat(errReply.path("message").asText()).isEqualTo("ERROR");
            } finally {
                rawRedisCommand("CLIENT", "UNPAUSE");
            }
            // Wait for StudyService.tick() reconcile after unpause
            Thread.sleep(1500);
            assertThat(sock.isConnected()).isTrue();
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom.toString());
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(schoolRoom), switcher.id().toString())).isTrue();
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(targetRoom.roomId()), switcher.id().toString())).isFalse();
            sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            var sync1 = receive(studyQ);
            assertThat(sync1.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(sync1.at("/me/seatId").asInt()).isEqualTo(1);
            long roomMs1 = sync1.at("/me/roomMs").asLong();
            assertThat(roomMs1).isGreaterThan(initialRoomMs);

            // 2) Two-socket switch during REAL Redis CLIENT PAUSE: client times out and closes newTab before unpause.
            var newTab = connect(switcher, null);
            var newTabJoin = listen(newTab, "/user/queue/join");
            assertThat(rawRedisCommand("CLIENT", "PAUSE", "3200", "ALL")).startsWith("+OK");
            try {
                newTab.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
                assertThat(newTabJoin.poll(800, TimeUnit.MILLISECONDS)).isNull();
                newTab.disconnect();
                Thread.sleep(2600);
            } finally {
                rawRedisCommand("CLIENT", "UNPAUSE");
            }
            Thread.sleep(1500);
            assertThat(sock.isConnected()).isTrue();
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom.toString());
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(targetRoom.roomId()), switcher.id().toString())).isFalse();
            sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            var sync2 = receive(studyQ);
            assertThat(sync2.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(sync2.at("/me/seatId").asInt()).isEqualTo(1);
            long roomMs2 = sync2.at("/me/roomMs").asLong();
            assertThat(roomMs2).isGreaterThan(roomMs1);

            // 3) Buffered EVALSHA membership.lua race: authorizeJoin & ensureRuntime succeed FIRST,
            //    then Redis pauses RIGHT BEFORE membership.lua is sent over TCP; after timeout and unpause,
            //    membership.lua's Redis TIME deadline check aborts the delayed execution without detaching schoolRoom.
            joinQ.clear();
            AtomicBoolean injected = new AtomicBoolean(false);
            doAnswer(inv -> {
                if (injected.compareAndSet(false, true)) {
                    assertThat(rawRedisCommand("CLIENT", "PAUSE", "3200", "ALL")).startsWith("+OK");
                }
                return inv.callRealMethod();
            }).when(joinRepoSpy).join(eq(targetRoom.roomId()), any(), anyString(), anyLong(), any(), anyBoolean(), anyString());
            try {
                sock.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
                JsonNode errReply = joinQ.poll(5, TimeUnit.SECONDS);
                assertThat(injected.get()).isTrue();
                assertThat(errReply).isNotNull();
                assertThat(errReply.path("message").asText()).isEqualTo("ERROR");
            } finally {
                Mockito.reset(joinRepoSpy);
                rawRedisCommand("CLIENT", "UNPAUSE");
            }
            Thread.sleep(1500);
            assertThat(sock.isConnected()).isTrue();
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom.toString());
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(schoolRoom), switcher.id().toString())).isTrue();
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(targetRoom.roomId()), switcher.id().toString())).isFalse();
            sock.send("/app/room/" + schoolRoom + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            var sync3 = receive(studyQ);
            assertThat(sync3.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(sync3.at("/me/seatId").asInt()).isEqualTo(1);
            assertThat(sync3.at("/me/roomMs").asLong()).isGreaterThan(roomMs2);

            // 4) After recovery, retrying the switch succeeds normally
            sock.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
            var recovered = receive(joinQ);
            assertThat(recovered.path("message").asText()).isEqualTo("OK");
            assertThat(recovered.path("layoutId").asText()).isEqualTo("club-solo-v1-4");
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(targetRoom.roomId().toString());
        } finally {
            if (sock.isConnected()) {
                sock.send("/app/room/" + schoolRoom + "/leave", Map.of());
                sock.send("/app/room/" + targetRoom.roomId() + "/leave", Map.of());
            }
        }
    }

    @Test
    void responsePathStallAfterRedisCommitAndClockSkewPreservePreviousRoomSeatAndClock() throws Exception {
        Guest owner = issue();
        Guest switcher = issue();
        Guest lobbyGuest = issue();
        var targetRoom = createFriendRoom(owner, "응답지연복구방", 4, 4, null);
        UUID schoolRoom1 = study.ids().get(0);
        UUID schoolRoom2 = study.ids().get(1);

        // Switcher joins schoolRoom1, moves to desk 1, sits and starts focus clock
        var sock = connect(switcher, null);
        var joinQ = listen(sock, "/user/queue/join");
        sock.send("/app/room/" + schoolRoom1 + "/join", Map.of());
        assertThat(receive(joinQ).path("message").asText()).isEqualTo("OK");

        var moveQ = listen(sock, "/user/queue/move-ack");
        var studyQ = listen(sock, "/user/queue/study");
        sock.send("/app/room/" + schoolRoom1 + "/move", Map.of("x", 1843.52, "y", 284.0, "seq", 1,
                "direction", "up", "isMoving", false, "jumping", false));
        assertThat(receive(moveQ).path("ok").asBoolean()).isTrue();
        sock.send("/app/room/" + schoolRoom1 + "/study", Map.of("action", "SIT", "requestId", UUID.randomUUID().toString(), "seatId", 1));
        var sat = receive(studyQ);
        assertThat(sat.path("code").asText()).isEqualTo("OK");
        assertThat(sat.at("/me/state").asText()).isEqualTo("FOCUS");
        long initialRoomMs = sat.at("/me/roomMs").asLong();

        try {
            // 1) Failure Mode B (single-socket, public -> friend):
            //    Redis ACTUALLY commits membership.lua JOIN (releasing schoolRoom1 & joining targetRoom),
            //    then response stalls > 2500ms (Lettuce QueryTimeoutException).
            //    Pending abort must atomically restore schoolRoom1 before StudyService.tick() reconcile evicts the seat.
            doAnswer(inv -> {
                var committed = (com.KimZo2.Back.domain.room.dto.JoinResult) inv.callRealMethod();
                assertThat(committed.status()).isEqualTo(JoinStatus.OK);
                assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(targetRoom.roomId().toString());
                assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(schoolRoom1), switcher.id().toString())).isFalse();
                throw new QueryTimeoutException("simulated response-path stall > 2500ms after Redis commit");
            }).when(joinRepoSpy).join(eq(targetRoom.roomId()), any(), anyString(), anyLong(), any(), anyBoolean(), anyString());
            try {
                sock.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
                assertThat(receive(joinQ).path("message").asText()).isEqualTo("ERROR");
            } finally {
                Mockito.reset(joinRepoSpy);
            }
            // Wait past StudyService.tick() reconcile interval (1s)
            Thread.sleep(1500);
            assertThat(sock.isConnected()).isTrue();
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom1.toString());
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(schoolRoom1), switcher.id().toString())).isTrue();
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(targetRoom.roomId()), switcher.id().toString())).isFalse();
            assertThat(redis.opsForHash().hasKey(KeyFactory.roomPos(schoolRoom1), switcher.id().toString())).isTrue();
            sock.send("/app/room/" + schoolRoom1 + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            var sync1 = receive(studyQ);
            assertThat(sync1.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(sync1.at("/me/seatId").asInt()).isEqualTo(1);
            long roomMs1 = sync1.at("/me/roomMs").asLong();
            assertThat(roomMs1).isGreaterThan(initialRoomMs);

            // 2) Failure Mode B (public -> public switch where EVALSHA is the first Redis command):
            doAnswer(inv -> {
                var committed = (com.KimZo2.Back.domain.room.dto.JoinResult) inv.callRealMethod();
                assertThat(committed.status()).isEqualTo(JoinStatus.OK);
                assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom2.toString());
                throw new QueryTimeoutException("simulated response-path stall on public-to-public switch");
            }).when(joinRepoSpy).join(eq(schoolRoom2), any(), anyString(), anyLong(), any(), anyBoolean(), anyString());
            try {
                sock.send("/app/room/" + schoolRoom2 + "/join", Map.of());
                assertThat(receive(joinQ).path("message").asText()).isEqualTo("ERROR");
            } finally {
                Mockito.reset(joinRepoSpy);
            }
            Thread.sleep(1500);
            assertThat(sock.isConnected()).isTrue();
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom1.toString());
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(schoolRoom2), switcher.id().toString())).isFalse();
            sock.send("/app/room/" + schoolRoom1 + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            var sync2 = receive(studyQ);
            assertThat(sync2.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(sync2.at("/me/seatId").asInt()).isEqualTo(1);
            long roomMs2 = sync2.at("/me/roomMs").asLong();
            assertThat(roomMs2).isGreaterThan(roomMs1);

            // 3) Failure Mode B (two-socket same-room handover response-path stall):
            //    New tab overwrites sessions[uid] in Redis, then response stalls -> original socket S1 is restored.
            var newTab = connect(switcher, null);
            var newTabJoin = listen(newTab, "/user/queue/join");
            doAnswer(inv -> {
                var committed = (com.KimZo2.Back.domain.room.dto.JoinResult) inv.callRealMethod();
                assertThat(committed.status()).isEqualTo(JoinStatus.ALREADY);
                throw new QueryTimeoutException("simulated response-path stall on same-room handover");
            }).when(joinRepoSpy).join(eq(schoolRoom1), any(), anyString(), anyLong(), any(), anyBoolean(), anyString());
            try {
                newTab.send("/app/room/" + schoolRoom1 + "/join", Map.of());
                assertThat(receive(newTabJoin).path("message").asText()).isEqualTo("ERROR");
            } finally {
                Mockito.reset(joinRepoSpy);
                newTab.disconnect();
            }
            Thread.sleep(1500);
            assertThat(sock.isConnected()).isTrue();
            sock.send("/app/room/" + schoolRoom1 + "/study", Map.of("action", "SYNC", "requestId", UUID.randomUUID().toString()));
            var sync3 = receive(studyQ);
            assertThat(sync3.at("/me/state").asText()).isEqualTo("FOCUS");
            assertThat(sync3.at("/me/seatId").asInt()).isEqualTo(1);
            long roomMs3 = sync3.at("/me/roomMs").asLong();
            assertThat(roomMs3).isGreaterThan(roomMs2);

            // 4) Failure Mode A (clock skew +5000ms) + tombstone protection:
            //    Even with App `now` 5000ms ahead of Redis, JoinRepositoryImpl uses Redis TIME,
            //    and an aborted attemptId tombstone rejects any delayed/replayed JOIN without touching schoolRoom1.
            String abortedAttempt = UUID.randomUUID().toString();
            joins.abortJoin(targetRoom.roomId(), switcher.id(), abortedAttempt, System.currentTimeMillis() + 5000L);
            RoomPrincipal principal = new RoomPrincipal(switcher.id(), switcher.nickname(), 1, true, Instant.now().plusSeconds(3600));
            var delayedAfterAbort = joins.join(targetRoom.roomId(), principal, "delayed-sid",
                    System.currentTimeMillis() + 5000L, schoolRoom1, false, abortedAttempt);
            assertThat(delayedAfterAbort.status()).isEqualTo(JoinStatus.ERROR);
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(schoolRoom1.toString());
            assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(targetRoom.roomId()), switcher.id().toString())).isFalse();

            // 5) Fresh lobby join response-path stall cleans up phantom occupant from targetRoom
            var lobbySock = connect(lobbyGuest, null);
            var lobbyJoinQ = listen(lobbySock, "/user/queue/join");
            doAnswer(inv -> {
                var committed = (com.KimZo2.Back.domain.room.dto.JoinResult) inv.callRealMethod();
                assertThat(committed.status()).isEqualTo(JoinStatus.OK);
                assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(targetRoom.roomId()), lobbyGuest.id().toString())).isTrue();
                throw new QueryTimeoutException("simulated response-path stall on fresh lobby join");
            }).when(joinRepoSpy).join(eq(targetRoom.roomId()), any(), anyString(), anyLong(), any(), anyBoolean(), anyString());
            try {
                lobbySock.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
                assertThat(receive(lobbyJoinQ).path("message").asText()).isEqualTo("ERROR");
            } finally {
                Mockito.reset(joinRepoSpy);
                lobbySock.disconnect();
            }
            await().atMost(3, TimeUnit.SECONDS).until(() ->
                    Boolean.FALSE.equals(redis.opsForSet().isMember(KeyFactory.roomMembers(targetRoom.roomId()), lobbyGuest.id().toString())));
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(lobbyGuest.id()))).isNull();

            // 6) Retry recovery: after all stalls & aborts, switching to targetRoom succeeds cleanly
            sock.send("/app/room/" + targetRoom.roomId() + "/join", Map.of("inviteToken", targetRoom.inviteToken()));
            var recovered = receive(joinQ);
            assertThat(recovered.path("message").asText()).isEqualTo("OK");
            assertThat(recovered.path("layoutId").asText()).isEqualTo("club-solo-v1-4");
            assertThat(redis.opsForValue().get(KeyFactory.userRoom(switcher.id()))).isEqualTo(targetRoom.roomId().toString());
        } finally {
            if (sock.isConnected()) {
                sock.send("/app/room/" + schoolRoom1 + "/leave", Map.of());
                sock.send("/app/room/" + schoolRoom2 + "/leave", Map.of());
                sock.send("/app/room/" + targetRoom.roomId() + "/leave", Map.of());
            }
        }
    }

    @Test
    void abortLuaDirectCapacityGuardNeverExceedsRoomMaximum() throws Exception {
        Guest u1 = issue();
        Guest u2 = issue();
        Guest u3 = issue();
        var roomA = createFriendRoom(u1, "직접정원가드A", 2, 4, null);
        var roomB = createFriendRoom(u1, "직접정원가드B", 4, 4, null);

        var s1 = connect(u1, null);
        var j1 = listen(s1, "/user/queue/join");
        s1.send("/app/room/" + roomA.roomId() + "/join", Map.of());
        assertThat(receive(j1).path("message").asText()).isEqualTo("OK");

        var s2 = connect(u2, null);
        var j2 = listen(s2, "/user/queue/join");
        s2.send("/app/room/" + roomA.roomId() + "/join", Map.of("inviteToken", roomA.inviteToken()));
        assertThat(receive(j2).path("message").asText()).isEqualTo("OK");

        // Direct Redis-level JOIN B for u1 (releases roomA -> 1/2), then u3 fills roomA -> 2/2,
        // then direct ABORT for u1 must respect roomMaximumPersonCnt=2 and never overflow to 3/2.
        String attemptId = UUID.randomUUID().toString();
        RoomPrincipal p1 = new RoomPrincipal(u1.id(), u1.nickname(), 1, true, Instant.now().plusSeconds(3600));
        var moved = joins.join(roomB.roomId(), p1, "direct-sid-b", System.currentTimeMillis(), roomA.roomId(), false, attemptId);
        assertThat(moved.status()).isEqualTo(JoinStatus.OK);

        var s3 = connect(u3, null);
        var j3 = listen(s3, "/user/queue/join");
        s3.send("/app/room/" + roomA.roomId() + "/join", Map.of("inviteToken", roomA.inviteToken()));
        assertThat(receive(j3).path("message").asText()).isEqualTo("OK");
        assertThat(redis.opsForSet().size(KeyFactory.roomMembers(roomA.roomId()))).isEqualTo(2L);

        var abortRes = joins.abortJoin(roomB.roomId(), u1.id(), attemptId, System.currentTimeMillis());
        assertThat(abortRes.status()).isEqualTo(JoinStatus.FULL);
        assertThat(redis.opsForSet().size(KeyFactory.roomMembers(roomA.roomId()))).isEqualTo(2L);
        assertThat(redis.opsForHash().get(KeyFactory.roomMeta(roomA.roomId()), "roomCurrentPersonCnt")).isEqualTo("2");
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(roomB.roomId()), u1.id().toString())).isFalse();
    }
}
