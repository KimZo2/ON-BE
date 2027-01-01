package com.KimZo2.Back;

import com.KimZo2.Back.domain.friendroom.FriendRoomRepository;
import com.KimZo2.Back.domain.friendroom.FriendRoomService;
import com.KimZo2.Back.domain.friendroom.InviteTokenCipher;
import com.KimZo2.Back.domain.friendroom.RecoveryCodeGenerator;
import com.KimZo2.Back.domain.friendroom.RecoveryRateLimiter;
import com.KimZo2.Back.global.exception.CustomException;
import com.KimZo2.Back.global.exception.ErrorCode;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "SPRING_PROFILES_ACTIVE", matches = "local")
@TestPropertySource(properties = {
        "app.friend-room.enabled=true",
        "app.friend-room.invite-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "app.friend-room.recovery.player-max-attempts=5",
        "app.friend-room.recovery.ip-max-attempts=8",
        "app.friend-room.recovery.window-seconds=600"
})
class LocalFriendRoomOwnerRecoveryTest extends LocalRoomFixture {
    @Autowired FriendRoomService friendRooms;
    @Autowired FriendRoomRepository friendRepo;
    @Autowired InviteTokenCipher cipher;
    @Autowired RecoveryCodeGenerator recoveryCodes;
    @Autowired @Qualifier("ownerRecoveryRateLimitLua") DefaultRedisScript<Long> ownerRecoveryRateLimitLua;
    @MockitoSpyBean RecoveryRateLimiter rateLimiterSpy;

    private final List<UUID> friendRoomIds = new CopyOnWriteArrayList<>();
    private final List<String> rateLimitKeys = new CopyOnWriteArrayList<>();

    @AfterEach
    void cleanUp() {
        Mockito.reset(rateLimiterSpy);
        for (UUID id : friendRoomIds) {
            friendRooms.purgeRoomRedisSafely(id);
            db.update("delete from rooms where id = ?", id);
        }
        friendRoomIds.clear();
        if (!rateLimitKeys.isEmpty()) {
            redis.delete(rateLimitKeys);
            rateLimitKeys.clear();
        }
        Set<String> rateKeys = redis.keys("rate:owner_recover:*");
        if (rateKeys != null && !rateKeys.isEmpty()) {
            redis.delete(rateKeys);
        }
    }

    private record CreatedRoom(UUID roomId, String inviteToken, String recoveryCode, UUID meetingId) {}

    private CreatedRoom createRoom(Guest owner, String name, String idempotencyKey) throws Exception {
        var req = post("/guest/rooms").cookie(owner.cookie())
                .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("name", name, "maxParticipants", 4, "durationHours", 4)));
        if (idempotencyKey != null) {
            req.header("Idempotency-Key", idempotencyKey);
        }
        var res = mvc.perform(req)
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.isSuccess").value(true))
                .andReturn().getResponse();
        JsonNode data = json.readTree(res.getContentAsByteArray()).path("data");
        UUID roomId = UUID.fromString(data.path("roomId").asText());
        if (!friendRoomIds.contains(roomId)) friendRoomIds.add(roomId);
        return new CreatedRoom(
                roomId,
                data.path("inviteToken").asText(),
                data.path("recoveryCode").isNull() ? null : data.path("recoveryCode").asText(),
                data.path("meetingId").isNull() ? null : UUID.fromString(data.path("meetingId").asText())
        );
    }

    @Test
    void createIssuesOneTimeCodeIdempotentReplayReturnsNullAndSecretsNeverExpose() throws Exception {
        Guest owner = issue();
        String idem = "idem-" + UUID.randomUUID();
        CreatedRoom first = createRoom(owner, "복구코드방", idem);
        assertThat(first.recoveryCode()).matches("([0-9A-HJKMNP-TV-Z]{4}-){6}[0-9A-HJKMNP-TV-Z]{2}");

        // DB stores only SHA-256 hash, never plaintext.
        String storedHash = db.queryForObject(
                "select code_hash from room_owner_recovery_codes where room_id = ? and revoked_at is null and used_at is null",
                String.class, first.roomId());
        assertThat(storedHash).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(storedHash).doesNotContain(first.recoveryCode());
        assertThat(recoveryCodes.hashRaw(first.recoveryCode())).contains(storedHash);

        // Idempotent replay must NOT re-display plaintext recoveryCode.
        CreatedRoom replay = createRoom(owner, "복구코드방", idem);
        assertThat(replay.roomId()).isEqualTo(first.roomId());
        assertThat(replay.recoveryCode()).isNull();

        // Preview and mine must never expose recoveryCode or codeHash.
        String previewBody = mvc.perform(post("/guest/rooms/invite/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("inviteToken", first.inviteToken()))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(previewBody).doesNotContain(first.recoveryCode()).doesNotContain(storedHash).doesNotContain("recoveryCode");

        String mineBody = mvc.perform(get("/guest/rooms/mine").cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.data[0].roomId").value(first.roomId().toString()))
                .andExpect(jsonPath("$.data[0].hasRecoveryCode").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(mineBody).doesNotContain(first.recoveryCode()).doesNotContain(storedHash);

        // DTO toString redaction check.
        assertThat(new FriendRoomService.RecoverOwnershipRequest(first.recoveryCode(), "op-1234567890123456").toString())
                .doesNotContain(first.recoveryCode()).doesNotContain("op-1234567890123456").contains("[REDACTED]");
        assertThat(new FriendRoomService.ReissueRecoveryCodeResponse(first.roomId(), first.recoveryCode(), Instant.now()).toString())
                .doesNotContain(first.recoveryCode()).contains("[REDACTED]");
    }

    @Test
    void recoveryTransfersOwnershipPreservesConnectionInviteOtherRoomsAndRetention() throws Exception {
        Guest ownerA = issue();
        Guest ownerB = issue();
        CreatedRoom room1 = createRoom(ownerA, "이전대상방", null);
        CreatedRoom room2 = createRoom(ownerA, "유지할다른방", null);

        // Owner A joins room1 over STOMP and stays connected.
        StompSession sockA = connect(ownerA, null);
        var joinQueue = listen(sockA, "/user/queue/join");
        sockA.send("/app/room/" + room1.roomId() + "/join", Map.of());
        JsonNode joinAck = receive(joinQueue);
        assertThat(joinAck.path("message").asText()).isEqualTo("OK");

        // Self-recovery by current owner returns 409 ALREADY_ROOM_OWNER without consuming code.
        mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerA.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "recoveryCode", room1.recoveryCode(),
                                "operationId", "self-" + UUID.randomUUID()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_ROOM_OWNER"))
                .andExpect(jsonPath("$.data.roomId").value(room1.roomId().toString()));

        // Owner B recovers room1 using lowercase + spaces + Crockford confusable chars (O/I/L).
        String messyCode = room1.recoveryCode().toLowerCase().replace("-", " ")
                .replace('0', 'o').replace('1', 'l');
        String opB = "op-" + UUID.randomUUID();
        var recoverRes = mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerB.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", messyCode, "operationId", opB))))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.data.roomId").value(room1.roomId().toString()))
                .andExpect(jsonPath("$.data.meetingState").value("ACTIVE"))
                .andReturn().getResponse();
        String newCodeB = json.readTree(recoverRes.getContentAsByteArray()).path("data").path("recoveryCode").asText();
        assertThat(newCodeB).matches("([0-9A-HJKMNP-TV-Z]{4}-){6}[0-9A-HJKMNP-TV-Z]{2}");
        assertThat(newCodeB).isNotEqualTo(room1.recoveryCode());

        // Old code cannot be reused.
        mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerA.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", room1.recoveryCode(), "operationId", "reuse-" + UUID.randomUUID()))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("RECOVERY_CODE_INVALID"));

        // Owner A lost ownership of room1 immediately, but still owns room2.
        mvc.perform(post("/guest/rooms/" + room1.roomId() + "/invite/copy").cookie(ownerA.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/guest/rooms/" + room1.roomId() + "/owner/recovery-code/reissue").cookie(ownerA.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/guest/rooms/mine").cookie(ownerA.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].roomId").value(room2.roomId().toString()));

        // Owner B now owns room1 and invite token is unchanged.
        mvc.perform(post("/guest/rooms/" + room1.roomId() + "/invite/copy").cookie(ownerB.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inviteToken").value(room1.inviteToken()));

        // Existing participant (Owner A) stays connected in Redis room members!
        assertThat(redis.opsForSet().isMember(KeyFactory.roomMembers(room1.roomId()), ownerA.id().toString())).isTrue();
        assertThat(sockA.isConnected()).isTrue();
        sockA.disconnect();

        // Retained room recovery must NOT start a meeting or extend retain_until.
        Instant fixedRetain = Instant.now().plusSeconds(10 * 86400L).truncatedTo(ChronoUnit.MICROS);
        db.update("update room_meetings set ended_at = now() where room_id = ? and ended_at is null", room1.roomId());
        db.update("update rooms set retain_until = ? where id = ?", Timestamp.from(fixedRetain), room1.roomId());
        Guest ownerC = issue();
        mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerC.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", newCodeB, "operationId", "ret-" + UUID.randomUUID()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.meetingState").value("RETAINED"))
                .andExpect(jsonPath("$.data.meetingId").isEmpty());
        Instant retainAfter = db.queryForObject("select retain_until from rooms where id = ?", Timestamp.class, room1.roomId()).toInstant();
        assertThat(retainAfter).isEqualTo(fixedRetain);
        Integer activeMeetings = db.queryForObject("select count(*) from room_meetings where room_id = ? and ended_at is null", Integer.class, room1.roomId());
        assertThat(activeMeetings).isZero();
    }

    @Test
    void responseLossOperationStatusChecksOwnershipPrincipalTtlAndSubsequentTransfer() throws Exception {
        Guest ownerA = issue();
        Guest ownerB = issue();
        Guest ownerC = issue();
        CreatedRoom room = createRoom(ownerA, "응답유실방", null);

        String opB = "op-loss-" + UUID.randomUUID();
        var recB = mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerB.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", room.recoveryCode(), "operationId", opB))))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        String codeB = json.readTree(recB.getContentAsByteArray()).path("data").path("recoveryCode").asText();

        // Re-sending exact same {recoveryCode, operationId} after response loss returns 409 RECOVERY_OPERATION_CONFLICT (not 404).
        mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerB.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", room.recoveryCode(), "operationId", opB))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("RECOVERY_OPERATION_CONFLICT"));

        // Duplicate operationId with new code also returns 409 RECOVERY_OPERATION_CONFLICT without consuming codeB.
        mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerB.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", codeB, "operationId", opB))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("RECOVERY_OPERATION_CONFLICT"));
        assertThat(friendRepo.hasActiveRecoveryCode(room.roomId())).isTrue();

        // Another user reusing ownerB's operationId cannot enumerate it and still gets 404 RECOVERY_CODE_INVALID.
        mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerC.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", room.recoveryCode(), "operationId", opB))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("RECOVERY_CODE_INVALID"));

        // Fresh operationId by current owner returns 409 ALREADY_ROOM_OWNER without consuming codeB.
        mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerB.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", codeB, "operationId", "fresh-self-" + UUID.randomUUID()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_ROOM_OWNER"));

        // Owner B confirms operation status (no recoveryCode in response) and can reissue.
        String statusBody = mvc.perform(get("/guest/rooms/owner/recover/operations/" + opB).cookie(ownerB.cookie()))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.data.operationId").value(opB))
                .andExpect(jsonPath("$.data.status").value("COMPLETED"))
                .andExpect(jsonPath("$.data.roomId").value(room.roomId().toString()))
                .andReturn().getResponse().getContentAsString();
        assertThat(statusBody).doesNotContain(codeB).doesNotContain("recoveryCode");

        // Another user (ownerA or ownerC) querying opB gets 404 RECOVERY_OPERATION_NOT_FOUND.
        mvc.perform(get("/guest/rooms/owner/recover/operations/" + opB).cookie(ownerA.cookie()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("RECOVERY_OPERATION_NOT_FOUND"));
        mvc.perform(get("/guest/rooms/owner/recover/operations/" + opB).cookie(ownerC.cookie()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("RECOVERY_OPERATION_NOT_FOUND"));

        // Owner B reissues after confirming operation -> gets new code and invalidates codeB.
        var reissued = mvc.perform(post("/guest/rooms/" + room.roomId() + "/owner/recovery-code/reissue").cookie(ownerB.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn().getResponse();
        String codeB2 = json.readTree(reissued.getContentAsByteArray()).path("data").path("recoveryCode").asText();
        assertThat(codeB2).isNotEqualTo(codeB);

        // Subsequent transfer to Owner C causes Owner B's opB confirmation to fail (no stale success!).
        String opC = "op-c-" + UUID.randomUUID();
        mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerC.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", codeB2, "operationId", opC))))
                .andExpect(status().isOk());

        mvc.perform(get("/guest/rooms/owner/recover/operations/" + opB).cookie(ownerB.cookie()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("RECOVERY_OPERATION_NOT_FOUND"));

        // Duplicate opC by ownerC on another room returns 409 RECOVERY_OPERATION_CONFLICT without consuming target room's code.
        CreatedRoom otherRoom = createRoom(ownerA, "다른방충돌", null);
        mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerC.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", otherRoom.recoveryCode(), "operationId", opC))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("RECOVERY_OPERATION_CONFLICT"));
        // otherRoom's code was NOT consumed!
        assertThat(friendRepo.hasActiveRecoveryCode(otherRoom.roomId())).isTrue();

        // Operation TTL expiry hides status and lifecycle sweep cleans up row.
        db.update("update room_owner_recovery_operations set expires_at = now() - interval '1 second' where operation_id = ?", opC);
        mvc.perform(get("/guest/rooms/owner/recover/operations/" + opC).cookie(ownerC.cookie()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("RECOVERY_OPERATION_NOT_FOUND"));
        friendRooms.processLifecycle();
        Integer remainingOpC = db.queryForObject(
                "select count(*) from room_owner_recovery_operations where operation_id = ?", Integer.class, opC);
        assertThat(remainingOpC).isZero();
    }

    @Test
    void indistinguishableErrorsForMalformedUnknownUsedRevokedAndExpiredRoom() throws Exception {
        Guest owner = issue();
        Guest guest1 = issue();
        Guest guest2 = issue();
        CreatedRoom room = createRoom(owner, "열거방지방", null);

        // Revoke initial code via reissue
        var reissued = mvc.perform(post("/guest/rooms/" + room.roomId() + "/owner/recovery-code/reissue").cookie(owner.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        String code2 = json.readTree(reissued.getContentAsByteArray()).path("data").path("recoveryCode").asText();

        // Expire room2
        CreatedRoom expiredRoom = createRoom(owner, "만료방", null);
        db.update("update room_meetings set ended_at = now() - interval '31 days' where room_id = ?", expiredRoom.roomId());
        db.update("update rooms set retain_until = now() - interval '1 day' where id = ?", expiredRoom.roomId());

        List<String> invalidCodes = List.of(
                "not-a-code",
                "0000-0000-0000-0000-0000-0000-00",
                room.recoveryCode(), // revoked
                expiredRoom.recoveryCode() // expired room
        );
        Set<String> errorBodies = new HashSet<>();
        for (int i = 0; i < invalidCodes.size(); i++) {
            Guest caller = (i < 2) ? guest1 : guest2;
            String body = mvc.perform(post("/guest/rooms/owner/recover").cookie(caller.cookie())
                            .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of(
                                    "recoveryCode", invalidCodes.get(i),
                                    "operationId", "enum-" + i + "-" + UUID.randomUUID()))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("RECOVERY_CODE_INVALID"))
                    .andReturn().getResponse().getContentAsString();
            errorBodies.add(body);
        }
        // All 4 distinct failure reasons produce the exact same external response body.
        assertThat(errorBodies).hasSize(1);
        assertThat(code2).isNotBlank();
    }

    @Test
    void legacyFriendRoomMigrationAllowsFirstIssueAndPreservesPublicRooms() throws Exception {
        // Re-running migration script is idempotent.
        String sql = new ClassPathResource("db/friend_rooms.sql").getContentAsString(StandardCharsets.UTF_8);
        db.execute(sql);

        Guest owner = issue();
        UUID legacyRoomId = UUID.randomUUID();
        friendRoomIds.add(legacyRoomId);
        String token = cipher.generateToken();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        friendRepo.insertFriendRoom(legacyRoomId, "레거시4-2방", 4, "club-solo-v1-4", 240,
                owner.id(), now, null, UUID.randomUUID(), cipher.hashToken(token),
                cipher.encrypt(legacyRoomId, token), UUID.randomUUID(), now.plusSeconds(14400));

        // Before first issuance: hasRecoveryCode is false.
        mvc.perform(get("/guest/rooms/mine").cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].roomId").value(legacyRoomId.toString()))
                .andExpect(jsonPath("$.data[0].hasRecoveryCode").value(false));

        // Valid owner issues first recovery code.
        var issued = mvc.perform(post("/guest/rooms/" + legacyRoomId + "/owner/recovery-code/reissue").cookie(owner.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        String code = json.readTree(issued.getContentAsByteArray()).path("data").path("recoveryCode").asText();
        assertThat(code).matches("([0-9A-HJKMNP-TV-Z]{4}-){6}[0-9A-HJKMNP-TV-Z]{2}");

        mvc.perform(get("/guest/rooms/mine").cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].hasRecoveryCode").value(true));

        // Public school rooms remain unaffected (3 seeded public rooms).
        mvc.perform(get("/room?page=1&size=6").cookie(owner.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rooms.length()").value(3));
    }

    @Test
    void concurrentRecoveryAllowsExactlyOneWinnerAndSerializesWithReissue() throws Exception {
        Guest ownerA = issue();
        Guest guestB = issue();
        Guest guestC = issue();
        CreatedRoom room = createRoom(ownerA, "동시복구방", null);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Callable<Integer> attemptB = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mvc.perform(post("/guest/rooms/owner/recover").cookie(guestB.cookie())
                                .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(Map.of("recoveryCode", room.recoveryCode(), "operationId", "conc-b-" + UUID.randomUUID()))))
                        .andReturn().getResponse().getStatus();
            };
            Callable<Integer> attemptC = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mvc.perform(post("/guest/rooms/owner/recover").cookie(guestC.cookie())
                                .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(Map.of("recoveryCode", room.recoveryCode(), "operationId", "conc-c-" + UUID.randomUUID()))))
                        .andReturn().getResponse().getStatus();
            };
            Future<Integer> fb = pool.submit(attemptB);
            Future<Integer> fc = pool.submit(attemptC);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            int sb = fb.get(10, TimeUnit.SECONDS);
            int sc = fc.get(10, TimeUnit.SECONDS);
            assertThat(List.of(sb, sc)).containsExactlyInAnyOrder(200, 404);

            UUID finalOwner = db.queryForObject("select owner_player_id from rooms where id = ?", UUID.class, room.roomId());
            assertThat(finalOwner).isEqualTo(sb == 200 ? guestB.id() : guestC.id());
            Integer activeCodeCount = db.queryForObject(
                    "select count(*) from room_owner_recovery_codes where room_id = ? and revoked_at is null and used_at is null",
                    Integer.class, room.roomId());
            assertThat(activeCodeCount).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rateLimitBlocksExcessAttemptsIgnoresUntrustedXffAndFailsClosedOnRedisError() throws Exception {
        Guest owner = issue();
        Guest attacker = issue();
        CreatedRoom room = createRoom(owner, "제한테스트방", null);

        // Player limit is 5 in this test class; 5 attempts allowed, 6th returns 429 with Retry-After.
        for (int i = 0; i < 5; i++) {
            mvc.perform(post("/guest/rooms/owner/recover").cookie(attacker.cookie())
                            .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                            .header("X-Forwarded-For", "203.0.113." + (i + 1)) // untrusted peer -> ignored
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of(
                                    "recoveryCode", "0000-0000-0000-0000-0000-0000-00",
                                    "operationId", "rl-" + i + "-" + UUID.randomUUID()))))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("RECOVERY_CODE_INVALID"));
        }
        mvc.perform(post("/guest/rooms/owner/recover").cookie(attacker.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .header("X-Forwarded-For", "203.0.113.99")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "recoveryCode", room.recoveryCode(),
                                "operationId", "rl-over-" + UUID.randomUUID()))))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.error.code").value("RECOVERY_RATE_LIMITED"));

        // Redis outage fails closed (503) on recovery, while PG-backed reissue continues working.
        Guest guestD = issue();
        doThrow(new CustomException(ErrorCode.RECOVERY_TEMPORARILY_UNAVAILABLE))
                .when(rateLimiterSpy).checkAndConsume(any(), anyString());

        mvc.perform(post("/guest/rooms/owner/recover").cookie(guestD.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of(
                                "recoveryCode", room.recoveryCode(),
                                "operationId", "redis-down-" + UUID.randomUUID()))))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("RECOVERY_TEMPORARILY_UNAVAILABLE"));

        // Ownership did NOT transfer during Redis outage.
        UUID stillOwner = db.queryForObject("select owner_player_id from rooms where id = ?", UUID.class, room.roomId());
        assertThat(stillOwner).isEqualTo(owner.id());

        // Reissue still works despite Redis outage.
        mvc.perform(post("/guest/rooms/" + room.roomId() + "/owner/recovery-code/reissue").cookie(owner.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roomId").value(room.roomId().toString()));
    }

    @Test
    void concurrentReissueVsRecoverAndExpiryVsRecoverAreSerialized() throws Exception {
        Guest ownerA = issue();
        Guest guestB = issue();
        CreatedRoom room = createRoom(ownerA, "재발급경합방", null);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Callable<Integer> reissueA = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mvc.perform(post("/guest/rooms/" + room.roomId() + "/owner/recovery-code/reissue").cookie(ownerA.cookie())
                                .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                        .andReturn().getResponse().getStatus();
            };
            Callable<Integer> recoverB = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mvc.perform(post("/guest/rooms/owner/recover").cookie(guestB.cookie())
                                .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(Map.of("recoveryCode", room.recoveryCode(), "operationId", "rr-" + UUID.randomUUID()))))
                        .andReturn().getResponse().getStatus();
            };
            Future<Integer> fa = pool.submit(reissueA);
            Future<Integer> fb = pool.submit(recoverB);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            int sa = fa.get(10, TimeUnit.SECONDS);
            int sb = fb.get(10, TimeUnit.SECONDS);
            // Either A reissued first (A=200, B=404) or B recovered first (A=403, B=200).
            assertThat((sa == 200 && sb == 404) || (sa == 403 && sb == 200)).isTrue();
            UUID finalOwner = db.queryForObject("select owner_player_id from rooms where id = ?", UUID.class, room.roomId());
            assertThat(finalOwner).isEqualTo(sb == 200 ? guestB.id() : ownerA.id());
            Integer activeCodes = db.queryForObject(
                    "select count(*) from room_owner_recovery_codes where room_id = ? and revoked_at is null and used_at is null",
                    Integer.class, room.roomId());
            assertThat(activeCodes).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        // Expiry vs recover serialization: expired room cannot be recovered and deletion succeeds cleanly.
        CreatedRoom expiring = createRoom(ownerA, "만료경합방", null);
        db.update("update room_meetings set ended_at = now() - interval '31 days' where room_id = ?", expiring.roomId());
        db.update("update rooms set retain_until = now() - interval '1 second' where id = ?", expiring.roomId());
        ExecutorService expPool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<Boolean> delFuture = expPool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return friendRooms.deleteExpiredRoomIfDue(expiring.roomId());
            });
            Future<Integer> recFuture = expPool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mvc.perform(post("/guest/rooms/owner/recover").cookie(guestB.cookie())
                                .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(Map.of("recoveryCode", expiring.recoveryCode(), "operationId", "exp-" + UUID.randomUUID()))))
                        .andReturn().getResponse().getStatus();
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            assertThat(delFuture.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(recFuture.get(10, TimeUnit.SECONDS)).isEqualTo(404);
            Integer roomExists = db.queryForObject("select count(*) from rooms where id = ?", Integer.class, expiring.roomId());
            assertThat(roomExists).isZero();
        } finally {
            expPool.shutdownNow();
        }
    }

    @Test
    void enforcesAuthGuestHeaderAndMemberRejectionOnRecoveryEndpoints() throws Exception {
        Guest owner = issue();
        CreatedRoom room = createRoom(owner, "인증검사방", null);

        // Unauthenticated -> 401
        mvc.perform(post("/guest/rooms/" + room.roomId() + "/owner/recovery-code/reissue")
                        .header("X-ON-Guest", "1"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/guest/rooms/owner/recover")
                        .header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", room.recoveryCode(), "operationId", "auth-" + UUID.randomUUID()))))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/guest/rooms/owner/recover/operations/" + UUID.randomUUID()))
                .andExpect(status().isUnauthorized());

        // Missing X-ON-Guest: 1 -> 403
        mvc.perform(post("/guest/rooms/" + room.roomId() + "/owner/recovery-code/reissue").cookie(owner.cookie()))
                .andExpect(status().isForbidden());
        mvc.perform(post("/guest/rooms/owner/recover").cookie(owner.cookie())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", room.recoveryCode(), "operationId", "hdr-" + UUID.randomUUID()))))
                .andExpect(status().isForbidden());

        // Member Bearer token -> 403
        mvc.perform(post("/guest/rooms/" + room.roomId() + "/owner/recovery-code/reissue")
                        .cookie(owner.cookie()).header("Authorization", bearer()).header("X-ON-Guest", "1"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/guest/rooms/owner/recover")
                        .cookie(owner.cookie()).header("Authorization", bearer()).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", room.recoveryCode(), "operationId", "mem-" + UUID.randomUUID()))))
                .andExpect(status().isForbidden());
        mvc.perform(get("/guest/rooms/owner/recover/operations/" + UUID.randomUUID())
                        .cookie(owner.cookie()).header("Authorization", bearer()))
                .andExpect(status().isForbidden());
    }

    @Test
    void concurrentDuplicateOperationIdReturnsOneSuccessAndOneConflict() throws Exception {
        Guest ownerA = issue();
        Guest guestB = issue();
        CreatedRoom room = createRoom(ownerA, "동시중복오퍼레이션방", null);
        String sharedOpId = "dup-op-" + UUID.randomUUID();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Callable<String> attempt = () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                var res = mvc.perform(post("/guest/rooms/owner/recover").cookie(guestB.cookie())
                                .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(Map.of("recoveryCode", room.recoveryCode(), "operationId", sharedOpId))))
                        .andReturn().getResponse();
                if (res.getStatus() == 200) return "200";
                return res.getStatus() + ":" + json.readTree(res.getContentAsByteArray()).path("error").path("code").asText();
            };
            Future<String> f1 = pool.submit(attempt);
            Future<String> f2 = pool.submit(attempt);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            assertThat(List.of(f1.get(10, TimeUnit.SECONDS), f2.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("200", "409:RECOVERY_OPERATION_CONFLICT");
            UUID finalOwner = db.queryForObject("select owner_player_id from rooms where id = ?", UUID.class, room.roomId());
            assertThat(finalOwner).isEqualTo(guestB.id());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void recoverySucceedsWhenBothGuestsUsedSameCreationIdempotencyKeyAndPreservesRoomsAndRetries() throws Exception {
        Guest ownerA = issue();
        Guest ownerB = issue();
        String sharedIdem = "shared-idem-" + UUID.randomUUID();

        CreatedRoom room1 = createRoom(ownerA, "A의방", sharedIdem);
        CreatedRoom room2 = createRoom(ownerB, "B의방", sharedIdem);

        // B recovers A's room1 despite both rooms having been created with the same Idempotency-Key.
        mvc.perform(post("/guest/rooms/owner/recover").cookie(ownerB.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("recoveryCode", room1.recoveryCode(), "operationId", "idem-rec-" + UUID.randomUUID()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roomId").value(room1.roomId().toString()));

        // Both rooms are preserved under ownerB, and room1's invite token is unchanged.
        mvc.perform(get("/guest/rooms/mine").cookie(ownerB.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));
        mvc.perform(post("/guest/rooms/" + room1.roomId() + "/invite/copy").cookie(ownerB.cookie())
                        .header("Origin", ORIGIN).header("X-ON-Guest", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.inviteToken").value(room1.inviteToken()));

        // B's creation retry with sharedIdem still replays room2 cleanly without conflict.
        CreatedRoom replayB = createRoom(ownerB, "B의방", sharedIdem);
        assertThat(replayB.roomId()).isEqualTo(room2.roomId());
        assertThat(replayB.recoveryCode()).isNull();

        // Concurrent create(guestC, raceIdem) + recover(guestC, room3 created by ownerA with raceIdem).
        Guest guestC = issue();
        String raceIdem = "race-idem-" + UUID.randomUUID();
        CreatedRoom room3 = createRoom(ownerA, "동시멱등원본방", raceIdem);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<CreatedRoom> createFuture = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return createRoom(guestC, "동시멱등C방", raceIdem);
            });
            Future<Integer> recoverFuture = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mvc.perform(post("/guest/rooms/owner/recover").cookie(guestC.cookie())
                                .header("Origin", ORIGIN).header("X-ON-Guest", "1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(Map.of("recoveryCode", room3.recoveryCode(), "operationId", "race-rec-" + UUID.randomUUID()))))
                        .andReturn().getResponse().getStatus();
            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            CreatedRoom room4 = createFuture.get(10, TimeUnit.SECONDS);
            assertThat(recoverFuture.get(10, TimeUnit.SECONDS)).isEqualTo(200);
            assertThat(room4.roomId()).isNotEqualTo(room3.roomId());
            CreatedRoom replayC = createRoom(guestC, "동시멱등C방", raceIdem);
            assertThat(replayC.roomId()).isEqualTo(room4.roomId());
            assertThat(replayC.recoveryCode()).isNull();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void trustedProxyMultipleXForwardedForHeadersEnforceIpRateLimitInRedis() {
        var trustedLimiter = new RecoveryRateLimiter(redis, ownerRecoveryRateLimitLua, 5, 8, 600, "127.0.0.1");
        List<UUID> players = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        // 8 attempts across 3 players with spoofed first XFF header and real proxy-appended second XFF header.
        for (int i = 0; i < 8; i++) {
            var req = new MockHttpServletRequest();
            req.setRemoteAddr("127.0.0.1");
            req.addHeader("X-Forwarded-For", "198.51.100." + (i + 1));
            req.addHeader("X-Forwarded-For", "203.0.113.77");
            String resolved = trustedLimiter.resolveClientIp(req);
            assertThat(resolved).isEqualTo("203.0.113.77");
            var decision = trustedLimiter.checkAndConsume(players.get(i % players.size()), resolved);
            assertThat(decision.allowed()).isTrue();
        }

        // 9th attempt from another player behind the same real IP must be blocked by IP limit.
        var req9 = new MockHttpServletRequest();
        req9.setRemoteAddr("127.0.0.1");
        req9.addHeader("X-Forwarded-For", "198.51.100.99");
        req9.addHeader("X-Forwarded-For", "203.0.113.77");
        var blocked = trustedLimiter.checkAndConsume(UUID.randomUUID(), trustedLimiter.resolveClientIp(req9));
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.retryAfterSeconds()).isGreaterThan(0L);
    }
}
