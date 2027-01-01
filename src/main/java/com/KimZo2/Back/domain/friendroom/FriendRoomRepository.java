package com.KimZo2.Back.domain.friendroom;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class FriendRoomRepository {
    public static final String ACCESS_MODE_FRIEND_INVITE = "FRIEND_INVITE";

    private final JdbcTemplate db;

    public record FriendRoomRecord(
            UUID id,
            String name,
            int maxParticipants,
            String layoutId,
            int defaultMinutes,
            UUID ownerPlayerId,
            boolean status,
            Instant createdAt,
            UUID meetingId,
            Instant meetingEndsAt,
            Instant retainUntil,
            String idempotencyKey
    ) {
        public int durationHours() {
            return defaultMinutes / 60;
        }
    }

    public record InviteRecord(
            UUID id,
            UUID roomId,
            String tokenHash,
            String tokenCiphertext,
            Instant createdAt
    ) {}

    public record RecoveryCodeRecord(
            UUID id,
            UUID roomId,
            String codeHash,
            Instant createdAt
    ) {}

    public record RecoveryOperationRecord(
            String operationId,
            UUID requesterPlayerId,
            UUID roomId,
            Instant completedAt,
            Instant expiresAt
    ) {}

    private record ActiveMeetingRow(UUID id, Instant endsAt) {}

    private static final String ROOM_SELECT = """
            SELECT r.id, r.name, r.max_participants, r.layout_id, r.default_minutes,
                   r.owner_player_id, r.status, r.created_at, m.id AS meeting_id,
                   m.ends_at, r.retain_until, r.idempotency_key
            FROM rooms r
            LEFT JOIN room_meetings m ON m.room_id = r.id AND m.ended_at IS NULL
            """;

    private static final RowMapper<FriendRoomRecord> ROOM_MAPPER = (rs, rowNum) -> mapRoom(rs);

    private static FriendRoomRecord mapRoom(ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp endsAt = rs.getTimestamp("ends_at");
        Timestamp retainUntil = rs.getTimestamp("retain_until");
        int defaultMinutes = rs.getInt("default_minutes");
        if (rs.wasNull() || defaultMinutes <= 0) defaultMinutes = 240;
        return new FriendRoomRecord(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getInt("max_participants"),
                rs.getString("layout_id"),
                defaultMinutes,
                rs.getObject("owner_player_id", UUID.class),
                rs.getBoolean("status"),
                created == null ? null : created.toInstant(),
                rs.getObject("meeting_id", UUID.class),
                endsAt == null ? null : endsAt.toInstant(),
                retainUntil == null ? null : retainUntil.toInstant(),
                rs.getString("idempotency_key")
        );
    }

    public Optional<FriendRoomRecord> findActiveById(UUID roomId) {
        return db.query(ROOM_SELECT + """
                        WHERE r.id = ? AND r.access_mode = ? AND r.status = true
                        """, ROOM_MAPPER, roomId, ACCESS_MODE_FRIEND_INVITE)
                .stream().findFirst();
    }

    public Optional<FriendRoomRecord> findActiveByIdForUpdate(UUID roomId) {
        Optional<FriendRoomRecord> base = db.query("""
                        SELECT r.id, r.name, r.max_participants, r.layout_id, r.default_minutes,
                               r.owner_player_id, r.status, r.created_at,
                               CAST(NULL AS uuid) AS meeting_id,
                               CAST(NULL AS timestamptz) AS ends_at,
                               r.retain_until, r.idempotency_key
                        FROM rooms r
                        WHERE r.id = ? AND r.access_mode = ? AND r.status = true
                        FOR UPDATE
                        """, ROOM_MAPPER, roomId, ACCESS_MODE_FRIEND_INVITE)
                .stream().findFirst();
        if (base.isEmpty()) return Optional.empty();
        FriendRoomRecord room = base.get();
        Optional<ActiveMeetingRow> meeting = db.query("""
                        SELECT id, ends_at
                        FROM room_meetings
                        WHERE room_id = ? AND ended_at IS NULL
                        FOR UPDATE
                        """, (rs, rowNum) -> new ActiveMeetingRow(
                        rs.getObject("id", UUID.class),
                        rs.getTimestamp("ends_at").toInstant()
                ), roomId).stream().findFirst();
        if (meeting.isEmpty()) return base;
        ActiveMeetingRow m = meeting.get();
        return Optional.of(new FriendRoomRecord(
                room.id(), room.name(), room.maxParticipants(), room.layoutId(), room.defaultMinutes(),
                room.ownerPlayerId(), room.status(), room.createdAt(), m.id(), m.endsAt(),
                room.retainUntil(), room.idempotencyKey()
        ));
    }

    public Optional<FriendRoomRecord> findByOwnerAndIdempotencyKey(UUID ownerId, String idempotencyKey) {
        return db.query(ROOM_SELECT + """
                        WHERE r.owner_player_id = ? AND r.idempotency_key = ?
                          AND r.access_mode = ? AND r.status = true
                        """, ROOM_MAPPER, ownerId, idempotencyKey, ACCESS_MODE_FRIEND_INVITE)
                .stream().findFirst();
    }

    public Optional<FriendRoomRecord> findActiveByTokenHash(String tokenHash) {
        return db.query("""
                        SELECT r.id, r.name, r.max_participants, r.layout_id, r.default_minutes,
                               r.owner_player_id, r.status, r.created_at, m.id AS meeting_id,
                               m.ends_at, r.retain_until, r.idempotency_key
                        FROM room_invites i
                        JOIN rooms r ON r.id = i.room_id
                        LEFT JOIN room_meetings m ON m.room_id = r.id AND m.ended_at IS NULL
                        WHERE i.token_hash = ? AND i.revoked_at IS NULL
                          AND r.access_mode = ? AND r.status = true
                        """, ROOM_MAPPER, tokenHash, ACCESS_MODE_FRIEND_INVITE)
                .stream().findFirst();
    }

    public Optional<InviteRecord> findActiveInviteByRoomId(UUID roomId) {
        return db.query("""
                        SELECT id, room_id, token_hash, token_ciphertext, created_at
                        FROM room_invites
                        WHERE room_id = ? AND revoked_at IS NULL
                        """, (rs, rowNum) -> new InviteRecord(
                        rs.getObject("id", UUID.class),
                        rs.getObject("room_id", UUID.class),
                        rs.getString("token_hash"),
                        rs.getString("token_ciphertext"),
                        rs.getTimestamp("created_at").toInstant()
                ), roomId).stream().findFirst();
    }

    public List<FriendRoomRecord> findOwnedActiveRooms(UUID ownerId) {
        return db.query(ROOM_SELECT + """
                        WHERE r.owner_player_id = ? AND r.access_mode = ? AND r.status = true
                        ORDER BY r.created_at DESC
                        """, ROOM_MAPPER, ownerId, ACCESS_MODE_FRIEND_INVITE);
    }

    public List<UUID> findRoomIdsWithEndedMeetings(Instant now) {
        return db.query("""
                        SELECT m.room_id
                        FROM room_meetings m
                        JOIN rooms r ON r.id = m.room_id
                        WHERE m.ended_at IS NULL AND m.ends_at <= ?
                          AND r.access_mode = ? AND r.status = true
                        """, (rs, rowNum) -> rs.getObject("room_id", UUID.class),
                Timestamp.from(now), ACCESS_MODE_FRIEND_INVITE);
    }

    public List<UUID> findExpiredRetainedRoomIds(Instant now) {
        return db.query("""
                        SELECT r.id
                        FROM rooms r
                        WHERE r.access_mode = ? AND r.status = true
                          AND r.retain_until IS NOT NULL AND r.retain_until <= ?
                          AND NOT EXISTS (
                              SELECT 1 FROM room_meetings m
                              WHERE m.room_id = r.id AND m.ended_at IS NULL
                          )
                        """, (rs, rowNum) -> rs.getObject("id", UUID.class),
                ACCESS_MODE_FRIEND_INVITE, Timestamp.from(now));
    }

    public void insertFriendRoom(UUID roomId, String name, int maxParticipants, String layoutId,
                                 int defaultMinutes, UUID ownerPlayerId, Instant now, String idempotencyKey,
                                 UUID inviteId, String tokenHash, String tokenCiphertext,
                                 UUID meetingId, Instant meetingEndsAt) {
        Timestamp tsNow = Timestamp.from(now);
        Timestamp tsEnds = Timestamp.from(meetingEndsAt);
        db.update("""
                INSERT INTO rooms (id, name, max_participants, is_private, room_time, current_participants,
                                   room_type, creator_id, status, created_at, access_mode, owner_player_id,
                                   layout_id, default_minutes, idempotency_key)
                VALUES (?, ?, ?, true, 0, 0, 1, NULL, true, ?, ?, ?, ?, ?, ?)
                """, roomId, name, maxParticipants, tsNow, ACCESS_MODE_FRIEND_INVITE,
                ownerPlayerId, layoutId, defaultMinutes, idempotencyKey);
        db.update("""
                INSERT INTO room_invites (id, room_id, token_hash, token_ciphertext, created_at)
                VALUES (?, ?, ?, ?, ?)
                """, inviteId, roomId, tokenHash, tokenCiphertext, tsNow);
        db.update("""
                INSERT INTO room_meetings (id, room_id, started_at, ends_at)
                VALUES (?, ?, ?, ?)
                """, meetingId, roomId, tsNow, tsEnds);
    }

    public int extendMeeting(UUID meetingId, Instant expectedEndsAt, Instant newEndsAt) {
        return db.update("""
                UPDATE room_meetings
                SET ends_at = ?
                WHERE id = ? AND ended_at IS NULL AND ends_at = ?
                """, Timestamp.from(newEndsAt), meetingId, Timestamp.from(expectedEndsAt));
    }

    public int closeMeeting(UUID meetingId, Instant endedAt) {
        return db.update("""
                UPDATE room_meetings
                SET ended_at = ?
                WHERE id = ? AND ended_at IS NULL
                """, Timestamp.from(endedAt), meetingId);
    }

    public void updateRetainUntil(UUID roomId, Instant retainUntil) {
        db.update("""
                UPDATE rooms
                SET retain_until = ?
                WHERE id = ? AND access_mode = ?
                """, retainUntil == null ? null : Timestamp.from(retainUntil), roomId, ACCESS_MODE_FRIEND_INVITE);
    }

    public void insertMeeting(UUID meetingId, UUID roomId, Instant startedAt, Instant endsAt) {
        db.update("""
                INSERT INTO room_meetings (id, room_id, started_at, ends_at)
                VALUES (?, ?, ?, ?)
                """, meetingId, roomId, Timestamp.from(startedAt), Timestamp.from(endsAt));
    }

    public int deleteFriendRoom(UUID roomId) {
        return db.update("""
                DELETE FROM rooms
                WHERE id = ? AND access_mode = ?
                """, roomId, ACCESS_MODE_FRIEND_INVITE);
    }

    public boolean isMeetingActive(UUID roomId, UUID meetingId) {
        Integer count = db.queryForObject("""
                SELECT COUNT(*)
                FROM room_meetings m
                JOIN rooms r ON r.id = m.room_id
                WHERE m.id = ? AND m.room_id = ? AND m.ended_at IS NULL
                  AND r.access_mode = ? AND r.status = true
                """, Integer.class, meetingId, roomId, ACCESS_MODE_FRIEND_INVITE);
        return count != null && count > 0;
    }

    public Optional<Instant> findMeetingEndedAt(UUID roomId, UUID meetingId) {
        return db.query("""
                SELECT m.ended_at
                FROM room_meetings m
                WHERE m.id = ? AND m.room_id = ? AND m.ended_at IS NOT NULL
                """, (rs, rowNum) -> rs.getTimestamp("ended_at").toInstant(), meetingId, roomId)
                .stream().findFirst();
    }

    public void insertRecoveryCode(UUID id, UUID roomId, String codeHash, Instant createdAt) {
        db.update("""
                INSERT INTO room_owner_recovery_codes (id, room_id, code_hash, created_at)
                VALUES (?, ?, ?, ?)
                """, id, roomId, codeHash, Timestamp.from(createdAt));
    }

    public Optional<RecoveryCodeRecord> findActiveRecoveryCodeByHash(String codeHash) {
        return db.query("""
                SELECT c.id, c.room_id, c.code_hash, c.created_at
                FROM room_owner_recovery_codes c
                JOIN rooms r ON r.id = c.room_id
                WHERE c.code_hash = ? AND c.revoked_at IS NULL AND c.used_at IS NULL
                  AND r.access_mode = ? AND r.status = true
                """, (rs, rowNum) -> new RecoveryCodeRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("room_id", UUID.class),
                rs.getString("code_hash"),
                rs.getTimestamp("created_at").toInstant()
        ), codeHash, ACCESS_MODE_FRIEND_INVITE).stream().findFirst();
    }

    public Optional<RecoveryCodeRecord> findActiveRecoveryCodeByRoomIdForUpdate(UUID roomId) {
        return db.query("""
                SELECT id, room_id, code_hash, created_at
                FROM room_owner_recovery_codes
                WHERE room_id = ? AND revoked_at IS NULL AND used_at IS NULL
                FOR UPDATE
                """, (rs, rowNum) -> new RecoveryCodeRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("room_id", UUID.class),
                rs.getString("code_hash"),
                rs.getTimestamp("created_at").toInstant()
        ), roomId).stream().findFirst();
    }

    public int revokeActiveRecoveryCodes(UUID roomId, Instant now) {
        return db.update("""
                UPDATE room_owner_recovery_codes
                SET revoked_at = ?
                WHERE room_id = ? AND revoked_at IS NULL AND used_at IS NULL
                """, Timestamp.from(now), roomId);
    }

    public int markRecoveryCodeUsed(UUID codeId, Instant now) {
        return db.update("""
                UPDATE room_owner_recovery_codes
                SET used_at = ?
                WHERE id = ? AND revoked_at IS NULL AND used_at IS NULL
                """, Timestamp.from(now), codeId);
    }

    public int updateRoomOwner(UUID roomId, UUID newOwnerPlayerId) {
        return db.update("""
                UPDATE rooms
                SET owner_player_id = ?, idempotency_key = NULL
                WHERE id = ? AND access_mode = ? AND status = true
                """, newOwnerPlayerId, roomId, ACCESS_MODE_FRIEND_INVITE);
    }

    public boolean hasActiveRecoveryCode(UUID roomId) {
        Integer count = db.queryForObject("""
                SELECT COUNT(*)
                FROM room_owner_recovery_codes
                WHERE room_id = ? AND revoked_at IS NULL AND used_at IS NULL
                """, Integer.class, roomId);
        return count != null && count > 0;
    }

    public int insertRecoveryOperation(String operationId, UUID requesterPlayerId, UUID roomId,
                                       Instant completedAt, Instant expiresAt) {
        return db.update("""
                INSERT INTO room_owner_recovery_operations (operation_id, requester_player_id, room_id, completed_at, expires_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (requester_player_id, operation_id) DO NOTHING
                """, operationId, requesterPlayerId, roomId, Timestamp.from(completedAt), Timestamp.from(expiresAt));
    }

    public Optional<RecoveryOperationRecord> findRecoveryOperation(UUID requesterPlayerId, String operationId) {
        return db.query("""
                SELECT operation_id, requester_player_id, room_id, completed_at, expires_at
                FROM room_owner_recovery_operations
                WHERE requester_player_id = ? AND operation_id = ?
                """, (rs, rowNum) -> new RecoveryOperationRecord(
                rs.getString("operation_id"),
                rs.getObject("requester_player_id", UUID.class),
                rs.getObject("room_id", UUID.class),
                rs.getTimestamp("completed_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant()
        ), requesterPlayerId, operationId).stream().findFirst();
    }

    public int deleteExpiredRecoveryOperations(Instant now) {
        return db.update("""
                DELETE FROM room_owner_recovery_operations
                WHERE expires_at <= ?
                """, Timestamp.from(now));
    }
}
