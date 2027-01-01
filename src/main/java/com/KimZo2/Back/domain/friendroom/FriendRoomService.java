package com.KimZo2.Back.domain.friendroom;

import com.KimZo2.Back.domain.friendroom.FriendRoomRepository.FriendRoomRecord;
import com.KimZo2.Back.domain.friendroom.FriendRoomRepository.InviteRecord;
import com.KimZo2.Back.domain.friendroom.FriendRoomRepository.RecoveryCodeRecord;
import com.KimZo2.Back.domain.friendroom.FriendRoomRepository.RecoveryOperationRecord;
import com.KimZo2.Back.domain.room.dto.JoinResult.JoinStatus;
import com.KimZo2.Back.domain.roomparticipation.RoomConnections;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.study.RoomLayout;
import com.KimZo2.Back.domain.study.RoomLayouts;
import com.KimZo2.Back.domain.study.StudyService;
import com.KimZo2.Back.global.exception.CustomException;
import com.KimZo2.Back.global.exception.ErrorCode;
import com.KimZo2.Back.global.util.KeyFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Service
@Slf4j
public class FriendRoomService {
    public static final String ROOM_KIND_FRIEND_SOLO = "FRIEND_SOLO";
    public static final String MEETING_STATE_ACTIVE = "ACTIVE";
    public static final String MEETING_STATE_RETAINED = "RETAINED";
    public static final Duration EXTEND_WINDOW = Duration.ofMinutes(30);
    public static final Duration EXTEND_BY = Duration.ofMinutes(120);
    public static final Duration RETENTION_DURATION = Duration.ofDays(30);

    private static final Set<Integer> ALLOWED_HOURS = Set.of(4, 6, 8);
    private static final int DEFAULT_HOURS = 4;
    private static final int MIN_CAPACITY = 2;
    private static final int MAX_CAPACITY = 12;
    private static final int MAX_NAME_LENGTH = 40;
    private static final String MEETING_ID_PENDING = "PENDING";
    private static final String MEETING_ID_EMPTY_SENTINEL = "__EMPTY__";
    private static final long PENDING_ORPHAN_GRACE_MS = 5_000L;

    private final boolean enabled;
    private final int liveTtlSeconds;
    private final Duration recoveryOperationTtl;
    private final Clock clock;
    private final FriendRoomRepository repository;
    private final InviteTokenCipher cipher;
    private final RecoveryCodeGenerator recoveryCodes;
    private final RecoveryRateLimiter recoveryRateLimiter;
    private final RoomLayouts layouts;
    private final StringRedisTemplate redis;
    private final TransactionTemplate transactions;
    private final StudyService studies;
    private final RoomConnections connections;
    private final SimpMessagingTemplate messages;
    private final DefaultRedisScript<Long> purgeFriendRoomLua;
    private final DefaultRedisScript<String> ensureFriendRoomRuntimeLua;
    private final DefaultRedisScript<Long> stampFriendRoomMeetingLua;

    public FriendRoomService(
            @Value("${app.friend-room.enabled:false}") boolean enabled,
            @Value("${app.room.session.presence-ttl-seconds:120}") int liveTtlSeconds,
            @Value("${app.friend-room.recovery.operation-ttl-seconds:900}") long recoveryOperationTtlSeconds,
            Clock clock,
            FriendRoomRepository repository,
            InviteTokenCipher cipher,
            RecoveryCodeGenerator recoveryCodes,
            RecoveryRateLimiter recoveryRateLimiter,
            RoomLayouts layouts,
            StringRedisTemplate redis,
            TransactionTemplate transactions,
            StudyService studies,
            RoomConnections connections,
            SimpMessagingTemplate messages,
            @Qualifier("purgeFriendRoomLua") DefaultRedisScript<Long> purgeFriendRoomLua,
            @Qualifier("ensureFriendRoomRuntimeLua") DefaultRedisScript<String> ensureFriendRoomRuntimeLua,
            @Qualifier("stampFriendRoomMeetingLua") DefaultRedisScript<Long> stampFriendRoomMeetingLua
    ) {
        this.enabled = enabled;
        this.liveTtlSeconds = liveTtlSeconds;
        this.recoveryOperationTtl = Duration.ofSeconds(Math.max(60L, recoveryOperationTtlSeconds));
        this.clock = clock;
        this.repository = repository;
        this.cipher = cipher;
        this.recoveryCodes = recoveryCodes;
        this.recoveryRateLimiter = recoveryRateLimiter;
        this.layouts = layouts;
        this.redis = redis;
        this.transactions = transactions;
        this.studies = studies;
        this.connections = connections;
        this.messages = messages;
        this.purgeFriendRoomLua = purgeFriendRoomLua;
        this.ensureFriendRoomRuntimeLua = ensureFriendRoomRuntimeLua;
        this.stampFriendRoomMeetingLua = stampFriendRoomMeetingLua;
    }

    public boolean enabled() {
        return enabled;
    }

    public record CreateRequest(String name, Integer maxParticipants, Integer durationHours) {}

    public record CreatedRoomResponse(
            UUID roomId,
            String name,
            int maxParticipants,
            String layoutId,
            int durationHours,
            Instant serverNow,
            UUID meetingId,
            String meetingState,
            Instant meetingEndsAt,
            Instant retainUntil,
            String inviteToken,
            String recoveryCode
    ) {
        @Override
        public String toString() {
            return "CreatedRoomResponse[roomId=" + roomId + ", maxParticipants=" + maxParticipants
                    + ", layoutId=" + layoutId + ", durationHours=" + durationHours
                    + ", meetingState=" + meetingState
                    + ", inviteToken=[REDACTED], recoveryCode=[REDACTED]]";
        }
    }

    public record PreviewRequest(String inviteToken) {
        @Override
        public String toString() {
            return "PreviewRequest[inviteToken=[REDACTED]]";
        }
    }

    public record PreviewResponse(
            UUID roomId,
            String name,
            int maxParticipants,
            Integer currentParticipants,
            boolean full,
            String layoutId,
            int durationHours,
            Instant serverNow,
            UUID meetingId,
            String meetingState,
            Instant meetingEndsAt,
            Instant retainUntil
    ) {}

    public record CopyInviteResponse(UUID roomId, String inviteToken) {
        @Override
        public String toString() {
            return "CopyInviteResponse[roomId=" + roomId + ", inviteToken=[REDACTED]]";
        }
    }

    public record OwnedRoomSummary(
            UUID roomId,
            String name,
            int maxParticipants,
            String layoutId,
            int durationHours,
            Instant serverNow,
            UUID meetingId,
            String meetingState,
            Instant meetingEndsAt,
            Instant retainUntil,
            Integer currentParticipants,
            boolean hasRecoveryCode
    ) {}

    public record ReissueRecoveryCodeResponse(
            UUID roomId,
            String recoveryCode,
            Instant serverNow
    ) {
        @Override
        public String toString() {
            return "ReissueRecoveryCodeResponse[roomId=" + roomId + ", recoveryCode=[REDACTED], serverNow=" + serverNow + "]";
        }
    }

    public record RecoverOwnershipRequest(String recoveryCode, String operationId) {
        @Override
        public String toString() {
            return "RecoverOwnershipRequest[recoveryCode=[REDACTED], operationId=[REDACTED]]";
        }
    }

    public record RecoverOwnershipResponse(
            UUID roomId,
            String name,
            int maxParticipants,
            String layoutId,
            int durationHours,
            Instant serverNow,
            UUID meetingId,
            String meetingState,
            Instant meetingEndsAt,
            Instant retainUntil,
            String recoveryCode
    ) {
        @Override
        public String toString() {
            return "RecoverOwnershipResponse[roomId=" + roomId + ", meetingState=" + meetingState
                    + ", recoveryCode=[REDACTED]]";
        }
    }

    public record AlreadyOwnerData(
            UUID roomId,
            String name,
            String meetingState,
            Instant serverNow
    ) {}

    public record RecoveryOperationStatusResponse(
            String operationId,
            String status,
            UUID roomId,
            String name,
            String meetingState,
            Instant meetingEndsAt,
            Instant retainUntil,
            Instant serverNow
    ) {}

    public record ExtendMeetingRequest(UUID meetingId, Instant expectedEndsAt) {}

    public record ExtendMeetingResponse(
            UUID roomId,
            UUID meetingId,
            Instant previousEndsAt,
            Instant meetingEndsAt,
            int extendedByMinutes,
            Instant serverNow
    ) {}

    public record MeetingStateSnapshot(
            UUID roomId,
            UUID meetingId,
            String meetingState,
            Instant meetingEndsAt,
            Instant retainUntil,
            Instant serverNow
    ) {}

    public record ExtendedEvent(
            String type,
            UUID roomId,
            UUID meetingId,
            Instant previousEndsAt,
            Instant meetingEndsAt,
            Instant serverNow
    ) {}

    public record EndedEvent(
            String type,
            UUID roomId,
            UUID meetingId,
            Instant endedAt,
            Instant retainUntil,
            Instant serverNow
    ) {}

    public record JoinAuthResult(Decision decision, FriendRoomRecord room, UUID meetingId) {
        public JoinAuthResult(Decision decision, FriendRoomRecord room) {
            this(decision, room, null);
        }

        public enum Decision { NOT_FRIEND_ROOM, ALLOWED, ALLOWED_RETURNING, INVALID_INVITE, CLOSED_OR_NOT_FOUND }
    }

    public record CommitJoinResult(
            boolean accepted,
            JoinStatus failureStatus,
            FriendRoomRecord room,
            UUID meetingId,
            Instant meetingEndsAt,
            Instant serverNow,
            EndedEvent endedMeeting,
            UUID staleMeetingId,
            boolean retryJoin
    ) {
        public static CommitJoinResult accepted(FriendRoomRecord room, UUID meetingId, Instant meetingEndsAt, Instant serverNow) {
            return new CommitJoinResult(true, null, room, meetingId, meetingEndsAt, serverNow, null, null, false);
        }

        public static CommitJoinResult rejected(JoinStatus failureStatus) {
            return new CommitJoinResult(false, failureStatus, null, null, null, null, null, null, false);
        }

        public static CommitJoinResult rejectedWithEndedMeeting(JoinStatus failureStatus, EndedEvent endedMeeting) {
            return new CommitJoinResult(false, failureStatus, null, null, null, null, endedMeeting, null, false);
        }

        public static CommitJoinResult meetingEndedRetry(EndedEvent endedMeeting) {
            return new CommitJoinResult(false, null, null, null, null, null, endedMeeting, null, true);
        }

        public static CommitJoinResult staleMeetingRetry(UUID staleMeetingId, JoinStatus failureStatus, boolean retryJoin) {
            return new CommitJoinResult(false, failureStatus, null, null, null, null, null, staleMeetingId, retryJoin);
        }
    }

    private record EffectiveState(
            boolean expired,
            String meetingState,
            UUID meetingId,
            Instant meetingEndsAt,
            Instant retainUntil
    ) {
        boolean active() {
            return !expired && MEETING_STATE_ACTIVE.equals(meetingState);
        }
    }

    private EffectiveState effectiveState(FriendRoomRecord room, Instant now) {
        if (room.meetingId() != null && room.meetingEndsAt() != null) {
            Instant endsAt = room.meetingEndsAt().truncatedTo(ChronoUnit.MICROS);
            if (now.isBefore(endsAt)) {
                return new EffectiveState(false, MEETING_STATE_ACTIVE, room.meetingId(), endsAt, null);
            }
            Instant retainUntil = endsAt.plus(RETENTION_DURATION);
            if (!now.isBefore(retainUntil)) {
                return new EffectiveState(true, null, null, null, null);
            }
            return new EffectiveState(false, MEETING_STATE_RETAINED, null, null, retainUntil);
        }
        if (room.retainUntil() == null) {
            return new EffectiveState(true, null, null, null, null);
        }
        Instant retainUntil = room.retainUntil().truncatedTo(ChronoUnit.MICROS);
        if (!now.isBefore(retainUntil)) {
            return new EffectiveState(true, null, null, null, null);
        }
        return new EffectiveState(false, MEETING_STATE_RETAINED, null, null, retainUntil);
    }

    private Instant nowUtc() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    public CreatedRoomResponse create(RoomPrincipal user, CreateRequest request, String rawIdempotencyKey) {
        requireEnabled();
        requireGuest(user);
        if (request == null || request.name() == null) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        String name = request.name().trim();
        if (name.isEmpty() || name.length() > MAX_NAME_LENGTH) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        Integer maxParticipants = request.maxParticipants();
        if (maxParticipants == null || maxParticipants < MIN_CAPACITY || maxParticipants > MAX_CAPACITY) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        int durationHours = request.durationHours() == null ? DEFAULT_HOURS : request.durationHours();
        if (!ALLOWED_HOURS.contains(durationHours)) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        String idempotencyKey = normalizeIdempotencyKey(rawIdempotencyKey);
        if (!cipher.isConfigured()) {
            log.error("Friend room creation blocked: invite key is not configured");
            throw new CustomException(ErrorCode.ROOM_CREATION_FAILED);
        }
        String layoutId = RoomLayouts.friendSoloLayoutId(maxParticipants);
        if (layouts.find(layoutId).isEmpty()) {
            log.error("Friend room creation blocked: layout {} is not loaded", layoutId);
            throw new CustomException(ErrorCode.ROOM_CREATION_FAILED);
        }
        int defaultMinutes = durationHours * 60;

        CreatedRoomResponse created;
        try {
            created = transactions.execute(status -> {
                Instant now = nowUtc();
                if (idempotencyKey != null) {
                    var existing = repository.findByOwnerAndIdempotencyKey(user.id(), idempotencyKey);
                    if (existing.isPresent()) {
                        EffectiveState state = effectiveState(existing.get(), now);
                        if (state.expired()) {
                            repository.findActiveByIdForUpdate(existing.get().id()).ifPresent(locked -> {
                                if (effectiveState(locked, now).expired()) {
                                    repository.deleteFriendRoom(locked.id());
                                }
                            });
                        } else {
                            return replayExisting(existing.get(), state, now, name, maxParticipants, defaultMinutes);
                        }
                    }
                }
                Instant meetingEndsAt = now.plus(Duration.ofHours(durationHours));
                UUID roomId = UUID.randomUUID();
                UUID meetingId = UUID.randomUUID();
                String inviteToken = cipher.generateToken();
                String tokenHash = cipher.hashToken(inviteToken);
                String tokenCiphertext = cipher.encrypt(roomId, inviteToken);
                String recoveryCode = recoveryCodes.generateDisplayCode();
                String recoveryCodeHash = recoveryCodes.hashRaw(recoveryCode)
                        .orElseThrow(() -> new IllegalStateException("Generated recovery code could not be hashed"));
                repository.insertFriendRoom(roomId, name, maxParticipants, layoutId, defaultMinutes,
                        user.id(), now, idempotencyKey, UUID.randomUUID(), tokenHash, tokenCiphertext,
                        meetingId, meetingEndsAt);
                repository.insertRecoveryCode(UUID.randomUUID(), roomId, recoveryCodeHash, now);
                return new CreatedRoomResponse(roomId, name, maxParticipants, layoutId,
                        durationHours, now, meetingId, MEETING_STATE_ACTIVE, meetingEndsAt, null,
                        inviteToken, recoveryCode);
            });
        } catch (DataIntegrityViolationException conflict) {
            if (idempotencyKey != null) {
                Instant now = nowUtc();
                var existing = repository.findByOwnerAndIdempotencyKey(user.id(), idempotencyKey);
                if (existing.isPresent()) {
                    EffectiveState state = effectiveState(existing.get(), now);
                    if (!state.expired()) {
                        created = replayExisting(existing.get(), state, now, name, maxParticipants, defaultMinutes);
                    } else {
                        throw new CustomException(ErrorCode.ROOM_CREATION_FAILED);
                    }
                } else {
                    throw new CustomException(ErrorCode.ROOM_CREATION_FAILED);
                }
            } else {
                throw new CustomException(ErrorCode.ROOM_CREATION_FAILED);
            }
        } catch (CustomException e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("Friend room creation failed", e);
            throw new CustomException(ErrorCode.ROOM_CREATION_FAILED);
        }

        if (MEETING_STATE_ACTIVE.equals(created.meetingState())) {
            try {
                repository.findActiveById(created.roomId()).ifPresent(this::ensureRuntime);
            } catch (DataAccessException e) {
                log.warn("Friend room {} persisted in DB but initial Redis publish failed", created.roomId(), e);
            }
        }
        return created;
    }

    private CreatedRoomResponse replayExisting(FriendRoomRecord room, EffectiveState state, Instant now,
                                               String name, int maxParticipants, int defaultMinutes) {
        if (!room.name().equals(name) || room.maxParticipants() != maxParticipants || room.defaultMinutes() != defaultMinutes) {
            throw new CustomException(ErrorCode.IDEMPOTENCY_CONFLICT);
        }
        InviteRecord invite = repository.findActiveInviteByRoomId(room.id())
                .orElseThrow(() -> new CustomException(ErrorCode.ROOM_CREATION_FAILED));
        String token = cipher.decrypt(room.id(), invite.tokenCiphertext());
        return new CreatedRoomResponse(room.id(), room.name(), room.maxParticipants(), room.layoutId(),
                room.durationHours(), now, state.meetingId(), state.meetingState(),
                state.meetingEndsAt(), state.retainUntil(), token, null);
    }

    public PreviewResponse preview(String inviteToken) {
        requireEnabled();
        if (inviteToken == null || !inviteToken.matches("[A-Za-z0-9_-]{16,128}")) {
            throw new CustomException(ErrorCode.INVITE_INVALID);
        }
        String hash = cipher.hashToken(inviteToken);
        FriendRoomRecord room = repository.findActiveByTokenHash(hash)
                .orElseThrow(() -> new CustomException(ErrorCode.INVITE_INVALID));
        Instant now = nowUtc();
        EffectiveState state = effectiveState(room, now);
        if (state.expired()) {
            throw new CustomException(ErrorCode.INVITE_INVALID);
        }
        Integer count = state.active() ? readOccupancyReadOnly(room.id()) : 0;
        boolean full = state.active() && count != null && count >= room.maxParticipants();
        return new PreviewResponse(room.id(), room.name(), room.maxParticipants(), count, full,
                room.layoutId(), room.durationHours(), now, state.meetingId(), state.meetingState(),
                state.meetingEndsAt(), state.retainUntil());
    }

    public CopyInviteResponse copyInvite(RoomPrincipal user, UUID roomId) {
        requireEnabled();
        requireGuest(user);
        if (!cipher.isConfigured()) {
            throw new CustomException(ErrorCode.INTERNAL_SERVER_ERROR);
        }
        FriendRoomRecord room = repository.findActiveById(roomId)
                .orElseThrow(() -> new CustomException(ErrorCode.ROOM_NOT_FOUND));
        if (effectiveState(room, nowUtc()).expired()) {
            throw new CustomException(ErrorCode.ROOM_NOT_FOUND);
        }
        if (room.ownerPlayerId() == null || !room.ownerPlayerId().equals(user.id())) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }
        InviteRecord invite = repository.findActiveInviteByRoomId(roomId)
                .orElseThrow(() -> new CustomException(ErrorCode.ROOM_NOT_FOUND));
        String token = cipher.decrypt(roomId, invite.tokenCiphertext());
        return new CopyInviteResponse(roomId, token);
    }

    public List<OwnedRoomSummary> listMine(RoomPrincipal user) {
        requireEnabled();
        requireGuest(user);
        Instant now = nowUtc();
        List<OwnedRoomSummary> result = new ArrayList<>();
        for (FriendRoomRecord room : repository.findOwnedActiveRooms(user.id())) {
            EffectiveState state = effectiveState(room, now);
            if (state.expired()) continue;
            Integer count = state.active() ? readOccupancyReadOnly(room.id()) : 0;
            boolean hasRecoveryCode = repository.hasActiveRecoveryCode(room.id());
            result.add(new OwnedRoomSummary(
                    room.id(), room.name(), room.maxParticipants(), room.layoutId(),
                    room.durationHours(), now, state.meetingId(), state.meetingState(),
                    state.meetingEndsAt(), state.retainUntil(), count, hasRecoveryCode));
        }
        return result;
    }

    public ReissueRecoveryCodeResponse reissueRecoveryCode(RoomPrincipal user, UUID roomId) {
        requireEnabled();
        requireGuest(user);
        return transactions.execute(status -> {
            Instant now = nowUtc();
            FriendRoomRecord room = repository.findActiveByIdForUpdate(roomId)
                    .orElseThrow(() -> new CustomException(ErrorCode.ROOM_NOT_FOUND));
            if (effectiveState(room, now).expired()) {
                throw new CustomException(ErrorCode.ROOM_NOT_FOUND);
            }
            if (room.ownerPlayerId() == null || !room.ownerPlayerId().equals(user.id())) {
                throw new CustomException(ErrorCode.ACCESS_DENIED);
            }
            repository.revokeActiveRecoveryCodes(roomId, now);
            String newCode = recoveryCodes.generateDisplayCode();
            String newHash = recoveryCodes.hashRaw(newCode)
                    .orElseThrow(() -> new IllegalStateException("Generated recovery code could not be hashed"));
            repository.insertRecoveryCode(UUID.randomUUID(), roomId, newHash, now);
            return new ReissueRecoveryCodeResponse(roomId, newCode, now);
        });
    }

    public RecoveryRateLimiter.RateLimitDecision checkRecoveryRateLimit(UUID playerId, String clientIp) {
        return recoveryRateLimiter.checkAndConsume(playerId, clientIp);
    }

    public RecoverOwnershipResponse recoverOwnership(RoomPrincipal user, RecoverOwnershipRequest request) {
        requireEnabled();
        requireGuest(user);
        String operationId = normalizeOperationId(request == null ? null : request.operationId());
        if (repository.findRecoveryOperation(user.id(), operationId).isPresent()) {
            throw new CustomException(ErrorCode.RECOVERY_OPERATION_CONFLICT);
        }
        String submittedHash = recoveryCodes.hashRaw(request == null ? null : request.recoveryCode())
                .orElseThrow(() -> new CustomException(ErrorCode.RECOVERY_CODE_INVALID));

        Optional<RecoveryCodeRecord> candidate = repository.findActiveRecoveryCodeByHash(submittedHash);
        if (candidate.isEmpty()) {
            throw new CustomException(ErrorCode.RECOVERY_CODE_INVALID);
        }
        UUID roomId = candidate.get().roomId();

        return transactions.execute(status -> {
            Instant now = nowUtc();
            FriendRoomRecord room = repository.findActiveByIdForUpdate(roomId)
                    .orElseThrow(() -> new CustomException(ErrorCode.RECOVERY_CODE_INVALID));
            if (repository.findRecoveryOperation(user.id(), operationId).isPresent()) {
                throw new CustomException(ErrorCode.RECOVERY_OPERATION_CONFLICT);
            }
            EffectiveState state = effectiveState(room, now);
            if (state.expired()) {
                throw new CustomException(ErrorCode.RECOVERY_CODE_INVALID);
            }
            RecoveryCodeRecord activeCode = repository.findActiveRecoveryCodeByRoomIdForUpdate(roomId)
                    .orElseThrow(() -> new CustomException(ErrorCode.RECOVERY_CODE_INVALID));
            if (!recoveryCodes.hashesEqual(activeCode.codeHash(), submittedHash)) {
                throw new CustomException(ErrorCode.RECOVERY_CODE_INVALID);
            }
            if (room.ownerPlayerId() != null && room.ownerPlayerId().equals(user.id())) {
                throw new CustomException(ErrorCode.ALREADY_ROOM_OWNER,
                        new AlreadyOwnerData(room.id(), room.name(), state.meetingState(), now));
            }
            Instant expiresAt = now.plus(recoveryOperationTtl);
            int opInserted = repository.insertRecoveryOperation(operationId, user.id(), room.id(), now, expiresAt);
            if (opInserted != 1) {
                throw new CustomException(ErrorCode.RECOVERY_OPERATION_CONFLICT);
            }
            int marked = repository.markRecoveryCodeUsed(activeCode.id(), now);
            if (marked != 1) {
                throw new CustomException(ErrorCode.RECOVERY_CODE_INVALID);
            }
            int updatedOwner = repository.updateRoomOwner(room.id(), user.id());
            if (updatedOwner != 1) {
                throw new CustomException(ErrorCode.RECOVERY_CODE_INVALID);
            }
            String newCode = recoveryCodes.generateDisplayCode();
            String newHash = recoveryCodes.hashRaw(newCode)
                    .orElseThrow(() -> new IllegalStateException("Generated recovery code could not be hashed"));
            repository.insertRecoveryCode(UUID.randomUUID(), room.id(), newHash, now);
            return new RecoverOwnershipResponse(
                    room.id(), room.name(), room.maxParticipants(), room.layoutId(),
                    room.durationHours(), now, state.meetingId(), state.meetingState(),
                    state.meetingEndsAt(), state.retainUntil(), newCode);
        });
    }

    public RecoveryOperationStatusResponse getRecoveryOperationStatus(RoomPrincipal user, String rawOperationId) {
        requireEnabled();
        requireGuest(user);
        if (rawOperationId == null || !rawOperationId.trim().matches("[A-Za-z0-9_-]{16,64}")) {
            throw new CustomException(ErrorCode.RECOVERY_OPERATION_NOT_FOUND);
        }
        String operationId = rawOperationId.trim();
        Instant now = nowUtc();
        RecoveryOperationRecord op = repository.findRecoveryOperation(user.id(), operationId)
                .orElseThrow(() -> new CustomException(ErrorCode.RECOVERY_OPERATION_NOT_FOUND));
        if (!now.isBefore(op.expiresAt())) {
            throw new CustomException(ErrorCode.RECOVERY_OPERATION_NOT_FOUND);
        }
        FriendRoomRecord room = repository.findActiveById(op.roomId())
                .orElseThrow(() -> new CustomException(ErrorCode.RECOVERY_OPERATION_NOT_FOUND));
        EffectiveState state = effectiveState(room, now);
        if (state.expired()) {
            throw new CustomException(ErrorCode.RECOVERY_OPERATION_NOT_FOUND);
        }
        if (room.ownerPlayerId() == null || !room.ownerPlayerId().equals(user.id())) {
            throw new CustomException(ErrorCode.RECOVERY_OPERATION_NOT_FOUND);
        }
        return new RecoveryOperationStatusResponse(
                op.operationId(),
                "COMPLETED",
                room.id(),
                room.name(),
                state.meetingState(),
                state.meetingEndsAt(),
                state.retainUntil(),
                now
        );
    }

    private static String normalizeOperationId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        String trimmed = raw.trim();
        if (!trimmed.matches("[A-Za-z0-9_-]{16,64}")) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        return trimmed;
    }

    public ExtendMeetingResponse extendMeeting(RoomPrincipal user, UUID roomId, ExtendMeetingRequest req) {
        requireEnabled();
        requireGuest(user);
        if (req == null || req.meetingId() == null || req.expectedEndsAt() == null) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        if (!isActiveConnectedParticipant(roomId, user.id(), clock.millis())) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }

        ExtendMeetingResponse extended = transactions.execute(status -> {
            Instant now = nowUtc();
            FriendRoomRecord room = repository.findActiveByIdForUpdate(roomId)
                    .orElseThrow(() -> new CustomException(ErrorCode.MEETING_ENDED));
            EffectiveState state = effectiveState(room, now);
            if (!state.active()) {
                throw new CustomException(ErrorCode.MEETING_ENDED);
            }
            Instant currentEndsAt = state.meetingEndsAt();
            Instant expectedEndsAt = req.expectedEndsAt().truncatedTo(ChronoUnit.MICROS);
            if (!state.meetingId().equals(req.meetingId()) || !currentEndsAt.equals(expectedEndsAt)) {
                throw new CustomException(ErrorCode.MEETING_ALREADY_EXTENDED,
                        new MeetingStateSnapshot(roomId, state.meetingId(), MEETING_STATE_ACTIVE,
                                currentEndsAt, null, now));
            }
            if (now.isBefore(currentEndsAt.minus(EXTEND_WINDOW))) {
                throw new CustomException(ErrorCode.MEETING_EXTEND_TOO_EARLY);
            }
            Instant newEndsAt = currentEndsAt.plus(EXTEND_BY);
            int updated = repository.extendMeeting(state.meetingId(), currentEndsAt, newEndsAt);
            if (updated != 1) {
                FriendRoomRecord latest = repository.findActiveByIdForUpdate(roomId)
                        .orElseThrow(() -> new CustomException(ErrorCode.MEETING_ENDED));
                EffectiveState latestState = effectiveState(latest, now);
                if (!latestState.active()) {
                    throw new CustomException(ErrorCode.MEETING_ENDED);
                }
                throw new CustomException(ErrorCode.MEETING_ALREADY_EXTENDED,
                        new MeetingStateSnapshot(roomId, latestState.meetingId(), MEETING_STATE_ACTIVE,
                                latestState.meetingEndsAt(), null, now));
            }
            return new ExtendMeetingResponse(roomId, state.meetingId(), currentEndsAt, newEndsAt,
                    (int) EXTEND_BY.toMinutes(), now);
        });

        messages.convertAndSend("/topic/room/" + roomId + "/meeting",
                new ExtendedEvent("EXTENDED", extended.roomId(), extended.meetingId(),
                        extended.previousEndsAt(), extended.meetingEndsAt(), extended.serverNow()));
        return extended;
    }

    public JoinAuthResult authorizeJoin(UUID roomId, RoomPrincipal user, String inviteToken, long nowMs) {
        Optional<FriendRoomRecord> found = repository.findActiveById(roomId);
        if (found.isEmpty()) {
            return new JoinAuthResult(JoinAuthResult.Decision.NOT_FRIEND_ROOM, null);
        }
        if (!enabled || !user.guest()) {
            return new JoinAuthResult(JoinAuthResult.Decision.CLOSED_OR_NOT_FOUND, null);
        }
        FriendRoomRecord room = found.get();
        if (layouts.find(room.layoutId()).isEmpty()) {
            log.error("Friend room {} references unloaded layout {}", roomId, room.layoutId());
            return new JoinAuthResult(JoinAuthResult.Decision.CLOSED_OR_NOT_FOUND, null);
        }

        Instant now = nowUtc();
        EffectiveState state = effectiveState(room, now);
        if (state.expired()) {
            return new JoinAuthResult(JoinAuthResult.Decision.CLOSED_OR_NOT_FOUND, null);
        }

        JoinAuthResult.Decision decision;
        if (inviteToken != null && !inviteToken.isBlank()) {
            if (!inviteToken.matches("[A-Za-z0-9_-]{16,128}")) {
                return new JoinAuthResult(JoinAuthResult.Decision.INVALID_INVITE, room);
            }
            Optional<InviteRecord> activeInvite = repository.findActiveInviteByRoomId(roomId);
            if (activeInvite.isPresent()
                    && cipher.hashesEqual(activeInvite.get().tokenHash(), cipher.hashToken(inviteToken))) {
                decision = JoinAuthResult.Decision.ALLOWED;
            } else {
                return new JoinAuthResult(JoinAuthResult.Decision.INVALID_INVITE, room);
            }
        } else if (room.ownerPlayerId() != null && room.ownerPlayerId().equals(user.id())) {
            decision = JoinAuthResult.Decision.ALLOWED;
        } else if (state.active() && isReturningMember(roomId, user.id(), nowMs)) {
            decision = JoinAuthResult.Decision.ALLOWED_RETURNING;
        } else {
            return new JoinAuthResult(JoinAuthResult.Decision.INVALID_INVITE, room);
        }

        // If the previous meeting passed endsAt before the scheduler ran, close & clean up stale runtime first.
        if (!state.active() && room.meetingId() != null) {
            endMeetingIfDue(roomId);
            room = repository.findActiveById(roomId).orElse(null);
            if (room == null) {
                return new JoinAuthResult(JoinAuthResult.Decision.CLOSED_OR_NOT_FOUND, null);
            }
            state = effectiveState(room, nowUtc());
            if (state.expired()) {
                return new JoinAuthResult(JoinAuthResult.Decision.CLOSED_OR_NOT_FOUND, null);
            }
        }

        ensureRuntime(room);
        return new JoinAuthResult(decision, room, state.active() ? state.meetingId() : null);
    }

    public CommitJoinResult commitJoin(UUID roomId, RoomPrincipal user, String inviteToken, boolean returningOnly) {
        return commitJoin(roomId, user, inviteToken, returningOnly, null);
    }

    public CommitJoinResult commitJoin(UUID roomId, RoomPrincipal user, String inviteToken, boolean returningOnly, UUID expectedMeetingId) {
        return transactions.execute(status -> {
            Instant now = nowUtc();
            Optional<FriendRoomRecord> locked = repository.findActiveByIdForUpdate(roomId);
            if (locked.isEmpty()) {
                return CommitJoinResult.rejected(JoinStatus.CLOSED_OR_NOT_FOUND);
            }
            FriendRoomRecord room = locked.get();
            EffectiveState state = effectiveState(room, now);
            if (state.expired()) {
                return CommitJoinResult.rejected(JoinStatus.CLOSED_OR_NOT_FOUND);
            }

            boolean authorized;
            if (inviteToken != null && !inviteToken.isBlank()) {
                Optional<InviteRecord> activeInvite = repository.findActiveInviteByRoomId(roomId);
                authorized = activeInvite.isPresent()
                        && cipher.hashesEqual(activeInvite.get().tokenHash(), cipher.hashToken(inviteToken));
            } else if (room.ownerPlayerId() != null && room.ownerPlayerId().equals(user.id())) {
                authorized = true;
            } else {
                authorized = returningOnly && state.active();
            }

            if (state.active()) {
                if (!authorized) {
                    return CommitJoinResult.rejected(JoinStatus.INVALID_INVITE);
                }
                return CommitJoinResult.accepted(room, state.meetingId(), state.meetingEndsAt(), now);
            }

            // If an unclosed expired meeting still exists in DB, close it here and defer M2 start
            // until the caller aborts its speculative join and finalizes M1 cleanup/settlement/ENDED broadcast.
            if (room.meetingId() != null && room.meetingEndsAt() != null) {
                Instant scheduledEndsAt = room.meetingEndsAt().truncatedTo(ChronoUnit.MICROS);
                int closed = repository.closeMeeting(room.meetingId(), scheduledEndsAt);
                Instant retainUntil = scheduledEndsAt.plus(RETENTION_DURATION);
                repository.updateRetainUntil(roomId, retainUntil);
                EndedEvent ended = closed > 0
                        ? new EndedEvent("ENDED", roomId, room.meetingId(), scheduledEndsAt, retainUntil, now)
                        : null;
                if (!authorized) {
                    return CommitJoinResult.rejectedWithEndedMeeting(JoinStatus.INVALID_INVITE, ended);
                }
                return CommitJoinResult.meetingEndedRetry(ended);
            }

            // Another thread or instance closed expectedMeetingId between authorizeJoin and commitJoin.
            // Abort the speculative Redis join against the old meeting generation before starting M2.
            if (expectedMeetingId != null) {
                if (!authorized) {
                    return CommitJoinResult.staleMeetingRetry(expectedMeetingId, JoinStatus.INVALID_INVITE, false);
                }
                return CommitJoinResult.staleMeetingRetry(expectedMeetingId, null, true);
            }

            if (!authorized) {
                return CommitJoinResult.rejected(JoinStatus.INVALID_INVITE);
            }

            // Room is cleanly RETAINED and caller has valid invite or owner credential: start a fresh meeting.
            UUID newMeetingId = UUID.randomUUID();
            Instant newEndsAt = now.plus(Duration.ofMinutes(room.defaultMinutes()));
            repository.insertMeeting(newMeetingId, roomId, now, newEndsAt);
            repository.updateRetainUntil(roomId, null);
            return CommitJoinResult.accepted(room, newMeetingId, newEndsAt, now);
        });
    }

    public boolean endMeetingIfDue(UUID roomId) {
        synchronized (studies) {
            EndedEvent event = closeMeetingInDbIfDue(roomId);
            if (event == null) return false;
            finalizeEndedMeeting(event);
            return true;
        }
    }

    public EndedEvent closeMeetingInDbIfDue(UUID roomId) {
        return transactions.execute(status -> {
            Instant now = nowUtc();
            Optional<FriendRoomRecord> locked = repository.findActiveByIdForUpdate(roomId);
            if (locked.isEmpty()) return null;
            FriendRoomRecord room = locked.get();
            if (room.meetingId() == null || room.meetingEndsAt() == null) return null;
            Instant scheduledEndsAt = room.meetingEndsAt().truncatedTo(ChronoUnit.MICROS);
            if (now.isBefore(scheduledEndsAt)) return null;
            int closed = repository.closeMeeting(room.meetingId(), scheduledEndsAt);
            if (closed == 0) return null;
            Instant retainUntil = scheduledEndsAt.plus(RETENTION_DURATION);
            repository.updateRetainUntil(roomId, retainUntil);
            return new EndedEvent("ENDED", roomId, room.meetingId(), scheduledEndsAt, retainUntil, now);
        });
    }

    public void finalizeEndedMeeting(EndedEvent event) {
        if (event == null) return;
        synchronized (studies) {
            long settleAtMs = Math.min(event.serverNow().toEpochMilli(), event.endedAt().toEpochMilli());
            studies.endRoom(event.roomId(), event.meetingId(), settleAtMs);
            connections.markMeetingEnded(event.roomId(), event.meetingId());
            purgeRoomRedisSafely(event.roomId(), event.meetingId());
            messages.convertAndSend("/topic/room/" + event.roomId() + "/meeting", event);
        }
    }

    public void cleanupEndedMeetingLocally(UUID roomId, UUID endedMeetingId, long settleAtMs) {
        if (endedMeetingId == null) return;
        synchronized (studies) {
            studies.endRoom(roomId, endedMeetingId, settleAtMs);
            connections.markMeetingEnded(roomId, endedMeetingId);
            purgeRoomRedisSafely(roomId, endedMeetingId);
        }
    }

    public boolean deleteExpiredRoomIfDue(UUID roomId) {
        synchronized (studies) {
            Boolean deleted = transactions.execute(status -> {
                Instant now = nowUtc();
                Optional<FriendRoomRecord> locked = repository.findActiveByIdForUpdate(roomId);
                if (locked.isEmpty()) return false;
                FriendRoomRecord room = locked.get();
                EffectiveState state = effectiveState(room, now);
                if (!state.expired()) return false;
                return repository.deleteFriendRoom(roomId) > 0;
            });
            if (Boolean.TRUE.equals(deleted)) {
                studies.endRoom(roomId, null, clock.millis());
                purgeRoomRedisSafely(roomId);
                return true;
            }
            return false;
        }
    }

    public void processLifecycle() {
        if (!enabled) return;
        Instant now = nowUtc();
        try {
            for (UUID roomId : repository.findRoomIdsWithEndedMeetings(now)) {
                try {
                    endMeetingIfDue(roomId);
                } catch (RuntimeException e) {
                    log.warn("Failed to end due meeting for room {}", roomId, e);
                }
            }
            for (UUID roomId : repository.findExpiredRetainedRoomIds(now)) {
                try {
                    deleteExpiredRoomIfDue(roomId);
                } catch (RuntimeException e) {
                    log.warn("Failed to delete expired friend room {}", roomId, e);
                }
            }
            repository.deleteExpiredRecoveryOperations(now);
        } catch (DataAccessException e) {
            log.warn("Friend room lifecycle DB sweep failed", e);
        }
        reconcileOrphanedFriendRooms(now);
    }

    public void reconcileOrphanedFriendRooms(Instant now) {
        Set<String> activeIds;
        try {
            activeIds = redis.opsForSet().members(KeyFactory.roomActive());
        } catch (DataAccessException e) {
            log.warn("Could not read active room set during friend room reconciliation", e);
            return;
        }
        if (activeIds == null || activeIds.isEmpty()) return;
        for (String idStr : activeIds) {
            UUID roomId;
            try {
                roomId = UUID.fromString(idStr);
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            Object kind;
            Object rawMeetingId;
            Object rawLastActiveMs;
            try {
                List<Object> metaFields = redis.opsForHash().multiGet(
                        KeyFactory.roomMeta(roomId), List.of("roomKind", "meetingId", "lastActiveMs"));
                kind = metaFields != null && metaFields.size() > 0 ? metaFields.get(0) : null;
                rawMeetingId = metaFields != null && metaFields.size() > 1 ? metaFields.get(1) : null;
                rawLastActiveMs = metaFields != null && metaFields.size() > 2 ? metaFields.get(2) : null;
                if (!ROOM_KIND_FRIEND_SOLO.equals(kind)) continue;
            } catch (DataAccessException e) {
                log.warn("Could not inspect Redis metadata for room {}", roomId, e);
                continue;
            }
            String redisMeetingId = rawMeetingId == null ? null : rawMeetingId.toString();
            synchronized (studies) {
                try {
                    Optional<FriendRoomRecord> found = repository.findActiveById(roomId);
                    if (found.isPresent() && effectiveState(found.get(), now).active()) {
                        UUID activeMeetingId = found.get().meetingId();
                        if (redisMeetingId == null || redisMeetingId.isBlank() || MEETING_ID_PENDING.equals(redisMeetingId)) {
                            stampMeetingIdSafely(roomId, activeMeetingId);
                        } else if (!activeMeetingId.toString().equals(redisMeetingId)) {
                            UUID staleId = parseUuid(redisMeetingId);
                            if (staleId != null && !repository.isMeetingActive(roomId, staleId)) {
                                studies.endRoom(roomId, staleId, now.toEpochMilli());
                                connections.markMeetingEnded(roomId, staleId);
                                purgeRoomRedisSafely(roomId, staleId);
                            }
                        }
                        continue;
                    }
                    if (MEETING_ID_PENDING.equals(redisMeetingId)) {
                        long lastActive = parseLong(rawLastActiveMs, 0L);
                        if (now.toEpochMilli() - lastActive < PENDING_ORPHAN_GRACE_MS) {
                            continue;
                        }
                        purgeRoomRedisSafely(roomId, MEETING_ID_PENDING);
                    } else if (redisMeetingId == null || redisMeetingId.isBlank()) {
                        studies.endRoom(roomId, null, now.toEpochMilli());
                        purgeRoomRedisSafely(roomId, MEETING_ID_EMPTY_SENTINEL);
                    } else {
                        UUID staleId = parseUuid(redisMeetingId);
                        studies.endRoom(roomId, staleId, now.toEpochMilli());
                        if (staleId != null) {
                            connections.markMeetingEnded(roomId, staleId);
                        }
                        purgeRoomRedisSafely(roomId, redisMeetingId);
                    }
                } catch (DataAccessException e) {
                    log.warn("Could not reconcile friend room {} against DB", roomId, e);
                }
            }
        }
    }

    public void purgeRoomRedisSafely(UUID roomId) {
        purgeRoomRedisSafely(roomId, "");
    }

    public void purgeRoomRedisSafely(UUID roomId, UUID expectedMeetingId) {
        purgeRoomRedisSafely(roomId, expectedMeetingId == null ? "" : expectedMeetingId.toString());
    }

    private void purgeRoomRedisSafely(UUID roomId, String expectedMeetingId) {
        try {
            redis.execute(purgeFriendRoomLua, List.of(KeyFactory.roomMeta(roomId)),
                    roomId.toString(), expectedMeetingId == null ? "" : expectedMeetingId);
        } catch (DataAccessException e) {
            log.warn("Redis cleanup deferred for friend room {}", roomId, e);
        }
    }

    public UUID currentRedisMeetingId(UUID roomId) {
        try {
            Object raw = redis.opsForHash().get(KeyFactory.roomMeta(roomId), "meetingId");
            return raw == null ? null : parseUuid(raw.toString());
        } catch (DataAccessException e) {
            log.warn("Could not read Redis meetingId for friend room {}", roomId, e);
            return null;
        }
    }

    public void stampMeetingIdSafely(UUID roomId, UUID meetingId) {
        if (meetingId == null) return;
        try {
            redis.execute(stampFriendRoomMeetingLua, List.of(KeyFactory.roomMeta(roomId)), meetingId.toString());
        } catch (DataAccessException e) {
            log.warn("Could not stamp meetingId {} in Redis for friend room {}", meetingId, roomId, e);
        }
    }

    public Optional<FriendRoomRecord> findActive(UUID roomId) {
        return repository.findActiveById(roomId);
    }

    public void ensureRuntime(FriendRoomRecord room) {
        RoomLayout layout = layouts.require(room.layoutId());
        String metaKey = KeyFactory.roomMeta(room.id());
        long nowMs = clock.millis();
        long createdAtMs = room.createdAt() != null ? room.createdAt().toEpochMilli() : nowMs;
        String expectedMeetingId = room.meetingId() != null ? room.meetingId().toString() : MEETING_ID_PENDING;
        for (int attempt = 0; attempt < 2; attempt++) {
            String res = redis.execute(
                    ensureFriendRoomRuntimeLua,
                    List.of(metaKey),
                    room.id().toString(),
                    room.name(),
                    String.valueOf(room.maxParticipants()),
                    room.ownerPlayerId() == null ? "" : room.ownerPlayerId().toString(),
                    String.valueOf(createdAtMs),
                    String.valueOf(nowMs),
                    room.layoutId(),
                    String.valueOf(layout.spawnX()),
                    String.valueOf(layout.spawnY()),
                    layout.spawnDirection(),
                    expectedMeetingId
            );
            if (res == null || "OK".equals(res)) {
                return;
            }
            if (res.startsWith("CONFLICT:")) {
                UUID existingMeetingId = parseUuid(res.substring("CONFLICT:".length()));
                if (existingMeetingId != null && !repository.isMeetingActive(room.id(), existingMeetingId)) {
                    long settleAtMs = repository.findMeetingEndedAt(room.id(), existingMeetingId)
                            .map(ended -> Math.min(nowMs, ended.toEpochMilli()))
                            .orElse(nowMs);
                    cleanupEndedMeetingLocally(room.id(), existingMeetingId, settleAtMs);
                    continue;
                }
            }
            return;
        }
    }

    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isBlank() || MEETING_ID_PENDING.equals(raw)) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static long parseLong(Object raw, long fallback) {
        if (raw == null) return fallback;
        try {
            return Long.parseLong(raw.toString());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private boolean isActiveConnectedParticipant(UUID roomId, UUID userId, long nowMs) {
        String uid = userId.toString();
        String metaKey = KeyFactory.roomMeta(roomId);
        if (!"true".equals(redis.opsForHash().get(metaKey, "active"))) return false;
        if (!ROOM_KIND_FRIEND_SOLO.equals(redis.opsForHash().get(metaKey, "roomKind"))) return false;
        if (!roomId.toString().equals(redis.opsForValue().get(KeyFactory.userRoom(userId)))) return false;
        if (!Boolean.TRUE.equals(redis.opsForSet().isMember(KeyFactory.roomMembers(roomId), uid))) return false;
        if (!Boolean.TRUE.equals(redis.opsForHash().hasKey(KeyFactory.roomSessions(roomId), uid))) return false;
        Double seen = redis.opsForZSet().score(KeyFactory.roomSeen(roomId), uid);
        return seen != null && seen > nowMs - liveTtlSeconds * 1000L;
    }

    private boolean isReturningMember(UUID roomId, UUID userId, long now) {
        String uid = userId.toString();
        String current = redis.opsForValue().get(KeyFactory.userRoom(userId));
        if (!roomId.toString().equals(current)) return false;
        if (!Boolean.TRUE.equals(redis.opsForSet().isMember(KeyFactory.roomMembers(roomId), uid))) return false;
        if (Boolean.TRUE.equals(redis.opsForHash().hasKey(KeyFactory.roomSessions(roomId), uid))) {
            Double seen = redis.opsForZSet().score(KeyFactory.roomSeen(roomId), uid);
            return seen != null && seen > now - liveTtlSeconds * 1000L;
        }
        Double graceDeadline = redis.opsForZSet().score(KeyFactory.roomMeta(roomId) + ":grace", uid);
        return graceDeadline != null && graceDeadline >= now;
    }

    private Integer readOccupancyReadOnly(UUID roomId) {
        try {
            if (!Boolean.TRUE.equals(redis.hasKey(KeyFactory.roomMeta(roomId)))) {
                return 0;
            }
            Long size = redis.opsForSet().size(KeyFactory.roomMembers(roomId));
            return size == null ? 0 : Math.toIntExact(size);
        } catch (DataAccessException e) {
            log.warn("Could not read occupancy for friend room {}", roomId, e);
            return null;
        }
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }
    }

    private void requireGuest(RoomPrincipal user) {
        if (user == null || !user.guest()) {
            throw new CustomException(ErrorCode.ACCESS_DENIED);
        }
    }

    private static String normalizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        if (!trimmed.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        return trimmed;
    }
}
