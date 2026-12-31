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
            Instant meetingEndsAt,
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

    private static final String ROOM_SELECT = """
            SELECT r.id, r.name, r.max_participants, r.layout_id, r.default_minutes,
                   r.owner_player_id, r.status, r.created_at, m.ends_at, r.idempotency_key
            FROM rooms r
            LEFT JOIN room_meetings m ON m.room_id = r.id AND m.ended_at IS NULL
            """;

    private static final RowMapper<FriendRoomRecord> ROOM_MAPPER = (rs, rowNum) -> mapRoom(rs);

    private static FriendRoomRecord mapRoom(ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp endsAt = rs.getTimestamp("ends_at");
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
                endsAt == null ? null : endsAt.toInstant(),
                rs.getString("idempotency_key")
        );
    }

    public Optional<FriendRoomRecord> findActiveById(UUID roomId) {
        return db.query(ROOM_SELECT + """
                        WHERE r.id = ? AND r.access_mode = ? AND r.status = true
                        """, ROOM_MAPPER, roomId, ACCESS_MODE_FRIEND_INVITE)
                .stream().findFirst();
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
                               r.owner_player_id, r.status, r.created_at, m.ends_at, r.idempotency_key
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
}
