package com.KimZo2.Back.domain.friendroom;

import com.KimZo2.Back.domain.friendroom.FriendRoomRepository.FriendRoomRecord;
import com.KimZo2.Back.domain.friendroom.FriendRoomRepository.InviteRecord;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.study.RoomLayout;
import com.KimZo2.Back.domain.study.RoomLayouts;
import com.KimZo2.Back.global.exception.CustomException;
import com.KimZo2.Back.global.exception.ErrorCode;
import com.KimZo2.Back.global.util.KeyFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@Slf4j
public class FriendRoomService {
    public static final String ROOM_KIND_FRIEND_SOLO = "FRIEND_SOLO";
    private static final Set<Integer> ALLOWED_HOURS = Set.of(4, 6, 8);
    private static final int DEFAULT_HOURS = 4;
    private static final int MIN_CAPACITY = 2;
    private static final int MAX_CAPACITY = 12;
    private static final int MAX_NAME_LENGTH = 40;
    private static final Pattern POS_VERSION_PATTERN = Pattern.compile("\"version\"\\s*:\\s*(\\d+)");

    private final boolean enabled;
    private final int liveTtlSeconds;
    private final Clock clock;
    private final FriendRoomRepository repository;
    private final InviteTokenCipher cipher;
    private final RoomLayouts layouts;
    private final StringRedisTemplate redis;
    private final TransactionTemplate transactions;

    public FriendRoomService(
            @Value("${app.friend-room.enabled:false}") boolean enabled,
            @Value("${app.room.session.presence-ttl-seconds:120}") int liveTtlSeconds,
            Clock clock,
            FriendRoomRepository repository,
            InviteTokenCipher cipher,
            RoomLayouts layouts,
            StringRedisTemplate redis,
            TransactionTemplate transactions
    ) {
        this.enabled = enabled;
        this.liveTtlSeconds = liveTtlSeconds;
        this.clock = clock;
        this.repository = repository;
        this.cipher = cipher;
        this.layouts = layouts;
        this.redis = redis;
        this.transactions = transactions;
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
            Instant meetingEndsAt,
            String inviteToken
    ) {
        @Override
        public String toString() {
            return "CreatedRoomResponse[roomId=" + roomId + ", maxParticipants=" + maxParticipants
                    + ", layoutId=" + layoutId + ", durationHours=" + durationHours + ", inviteToken=[REDACTED]]";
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
            Instant meetingEndsAt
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
            Instant meetingEndsAt,
            Integer currentParticipants
    ) {}

    public record JoinAuthResult(Decision decision, FriendRoomRecord room) {
        public enum Decision { NOT_FRIEND_ROOM, ALLOWED, ALLOWED_RETURNING, INVALID_INVITE, CLOSED_OR_NOT_FOUND }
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
                if (idempotencyKey != null) {
                    var existing = repository.findByOwnerAndIdempotencyKey(user.id(), idempotencyKey);
                    if (existing.isPresent()) {
                        return replayExisting(existing.get(), name, maxParticipants, defaultMinutes);
                    }
                }
                Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
                Instant meetingEndsAt = now.plus(Duration.ofHours(durationHours));
                UUID roomId = UUID.randomUUID();
                String inviteToken = cipher.generateToken();
                String tokenHash = cipher.hashToken(inviteToken);
                String tokenCiphertext = cipher.encrypt(roomId, inviteToken);
                repository.insertFriendRoom(roomId, name, maxParticipants, layoutId, defaultMinutes,
                        user.id(), now, idempotencyKey, UUID.randomUUID(), tokenHash, tokenCiphertext,
                        UUID.randomUUID(), meetingEndsAt);
                return new CreatedRoomResponse(roomId, name, maxParticipants, layoutId,
                        durationHours, meetingEndsAt, inviteToken);
            });
        } catch (DataIntegrityViolationException conflict) {
            if (idempotencyKey != null) {
                var existing = repository.findByOwnerAndIdempotencyKey(user.id(), idempotencyKey);
                if (existing.isPresent()) {
                    created = replayExisting(existing.get(), name, maxParticipants, defaultMinutes);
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

        try {
            repository.findActiveById(created.roomId()).ifPresent(this::ensureRuntime);
        } catch (DataAccessException e) {
            log.warn("Friend room {} persisted in DB but initial Redis publish failed", created.roomId(), e);
        }
        return created;
    }

    private CreatedRoomResponse replayExisting(FriendRoomRecord room, String name, int maxParticipants, int defaultMinutes) {
        if (!room.name().equals(name) || room.maxParticipants() != maxParticipants || room.defaultMinutes() != defaultMinutes) {
            throw new CustomException(ErrorCode.IDEMPOTENCY_CONFLICT);
        }
        InviteRecord invite = repository.findActiveInviteByRoomId(room.id())
                .orElseThrow(() -> new CustomException(ErrorCode.ROOM_CREATION_FAILED));
        String token = cipher.decrypt(room.id(), invite.tokenCiphertext());
        return new CreatedRoomResponse(room.id(), room.name(), room.maxParticipants(), room.layoutId(),
                room.durationHours(), room.meetingEndsAt(), token);
    }

    public PreviewResponse preview(String inviteToken) {
        requireEnabled();
        if (inviteToken == null || !inviteToken.matches("[A-Za-z0-9_-]{16,128}")) {
            throw new CustomException(ErrorCode.INVITE_INVALID);
        }
        String hash = cipher.hashToken(inviteToken);
        FriendRoomRecord room = repository.findActiveByTokenHash(hash)
                .orElseThrow(() -> new CustomException(ErrorCode.INVITE_INVALID));
        Integer count = readOccupancyReadOnly(room.id());
        boolean full = count != null && count >= room.maxParticipants();
        return new PreviewResponse(room.id(), room.name(), room.maxParticipants(), count, full,
                room.layoutId(), room.durationHours(), room.meetingEndsAt());
    }

    public CopyInviteResponse copyInvite(RoomPrincipal user, UUID roomId) {
        requireEnabled();
        requireGuest(user);
        if (!cipher.isConfigured()) {
            throw new CustomException(ErrorCode.INTERNAL_SERVER_ERROR);
        }
        FriendRoomRecord room = repository.findActiveById(roomId)
                .orElseThrow(() -> new CustomException(ErrorCode.ROOM_NOT_FOUND));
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
        return repository.findOwnedActiveRooms(user.id()).stream()
                .map(room -> new OwnedRoomSummary(
                        room.id(), room.name(), room.maxParticipants(), room.layoutId(),
                        room.durationHours(), room.meetingEndsAt(), readOccupancyReadOnly(room.id())))
                .toList();
    }

    public JoinAuthResult authorizeJoin(UUID roomId, RoomPrincipal user, String inviteToken, long now) {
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

        if (inviteToken != null && !inviteToken.isBlank()) {
            if (!inviteToken.matches("[A-Za-z0-9_-]{16,128}")) {
                return new JoinAuthResult(JoinAuthResult.Decision.INVALID_INVITE, room);
            }
            Optional<InviteRecord> activeInvite = repository.findActiveInviteByRoomId(roomId);
            if (activeInvite.isPresent()
                    && cipher.hashesEqual(activeInvite.get().tokenHash(), cipher.hashToken(inviteToken))) {
                ensureRuntime(room);
                return new JoinAuthResult(JoinAuthResult.Decision.ALLOWED, room);
            }
            return new JoinAuthResult(JoinAuthResult.Decision.INVALID_INVITE, room);
        }

        if (room.ownerPlayerId() != null && room.ownerPlayerId().equals(user.id())) {
            ensureRuntime(room);
            return new JoinAuthResult(JoinAuthResult.Decision.ALLOWED, room);
        }
        if (isReturningMember(roomId, user.id(), now)) {
            ensureRuntime(room);
            return new JoinAuthResult(JoinAuthResult.Decision.ALLOWED_RETURNING, room);
        }
        return new JoinAuthResult(JoinAuthResult.Decision.INVALID_INVITE, room);
    }

    public Optional<FriendRoomRecord> findActive(UUID roomId) {
        return repository.findActiveById(roomId);
    }

    public void ensureRuntime(FriendRoomRecord room) {
        RoomLayout layout = layouts.require(room.layoutId());
        String metaKey = KeyFactory.roomMeta(room.id());
        Map<Object, Object> existing = redis.opsForHash().entries(metaKey);
        if (!"true".equals(existing.get("active"))
                || !ROOM_KIND_FRIEND_SOLO.equals(existing.get("roomKind"))
                || !room.layoutId().equals(existing.get("layoutId"))
                || !String.valueOf(room.maxParticipants()).equals(existing.get("roomMaximumPersonCnt"))) {
            long createdAtMs = room.createdAt() != null ? room.createdAt().toEpochMilli() : clock.millis();
            Long members = redis.opsForSet().size(KeyFactory.roomMembers(room.id()));
            long count = members == null ? 0L : members;
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("roomName", room.name());
            fields.put("visibility", "1");
            fields.put("roomBackgroundImg", "1");
            fields.put("roomMaximumPersonCnt", String.valueOf(room.maxParticipants()));
            fields.put("roomCurrentPersonCnt", String.valueOf(count));
            fields.put("peak", String.valueOf(count));
            fields.put("creatorId", room.ownerPlayerId() == null ? "" : room.ownerPlayerId().toString());
            fields.put("createdAtMs", String.valueOf(createdAtMs));
            fields.put("lastActiveMs", String.valueOf(createdAtMs));
            fields.put("ttlSec", "0");
            fields.put("state", "CREATED");
            fields.put("active", "true");
            fields.put("roomKind", ROOM_KIND_FRIEND_SOLO);
            fields.put("layoutId", room.layoutId());
            fields.put("spawnX", String.valueOf(layout.spawnX()));
            fields.put("spawnY", String.valueOf(layout.spawnY()));
            fields.put("spawnDir", layout.spawnDirection());
            if (!existing.containsKey("version")) {
                fields.put("version", String.valueOf(maxPositionVersion(room.id())));
            }
            redis.opsForHash().putAll(metaKey, fields);
            redis.opsForSet().add(KeyFactory.roomActive(), room.id().toString());
            redis.opsForZSet().addIfAbsent(KeyFactory.roomHot(), room.id().toString(), createdAtMs);
            redis.opsForZSet().remove(KeyFactory.roomPublic(), room.id().toString());
        }
    }

    private long maxPositionVersion(UUID roomId) {
        long max = 0L;
        for (Object value : redis.opsForHash().values(KeyFactory.roomPos(roomId))) {
            if (value instanceof String raw) {
                Matcher m = POS_VERSION_PATTERN.matcher(raw);
                if (m.find()) {
                    try {
                        max = Math.max(max, Long.parseLong(m.group(1)));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return max;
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
