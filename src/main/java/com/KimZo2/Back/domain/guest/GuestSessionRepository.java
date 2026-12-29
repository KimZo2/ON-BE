package com.KimZo2.Back.domain.guest;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class GuestSessionRepository {
    private final JdbcTemplate db;

    public Optional<GuestSession> find(String hash, Instant now) {
        return db.query("""
                SELECT s.id, p.id, p.nickname, p.avatar, s.expires_at
                FROM guest_sessions s JOIN players p ON p.id = s.player_id
                WHERE s.token_hash = ? AND s.expires_at > ? AND p.member_id IS NULL
                """, (rs, row) -> new GuestSession(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getString(3), rs.getInt(4), rs.getTimestamp(5).toInstant()), hash, Timestamp.from(now))
                .stream().findFirst();
    }

    public void lockPlayer(String hash) {
        // Renewal and collection take the same player lock first. Re-read both rows after waiting.
        db.queryForList("""
                SELECT p.id FROM players p JOIN guest_sessions s ON p.id = s.player_id
                WHERE s.token_hash = ? AND p.member_id IS NULL FOR UPDATE OF p
                """, UUID.class, hash);
    }

    @Transactional
    public Optional<Instant> deadline(UUID session, UUID player) {
        // A SELECT joining both tables before waiting can still observe the old session snapshot.
        // Take the player lock first, then start a fresh READ COMMITTED statement.
        if (db.queryForList("SELECT id FROM players WHERE id = ? AND member_id IS NULL FOR SHARE",
                UUID.class, player).isEmpty()) return Optional.empty();
        return db.query("SELECT expires_at FROM guest_sessions WHERE id = ? AND player_id = ?",
                (rs, i) -> rs.getTimestamp(1).toInstant(), session, player).stream().findFirst();
    }

    public void insert(GuestSession guest, String hash, Instant now) {
        db.update("INSERT INTO players (id, nickname, avatar, last_seen_at) VALUES (?, ?, ?, ?)",
                guest.playerId(), guest.nickname(), guest.avatar(), Timestamp.from(now));
        // Keep the old display columns populated for the rollback window.
        db.update("""
                INSERT INTO guest_sessions (id, player_id, token_hash, nickname, avatar, expires_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, guest.sessionId(), guest.playerId(), hash, guest.nickname(), guest.avatar(),
                Timestamp.from(guest.expiresAt()));
    }

    public void renew(GuestSession guest, Instant now) {
        int changed = db.update("""
                UPDATE guest_sessions SET expires_at = ?, nickname = ?, avatar = ?
                WHERE id = ? AND player_id = ? AND expires_at > ?
                """, Timestamp.from(guest.expiresAt()), guest.nickname(), guest.avatar(),
                guest.sessionId(), guest.playerId(), Timestamp.from(now));
        if (changed != 1) throw new IllegalStateException("Guest credential changed during renewal");
        db.update("UPDATE players SET last_seen_at = GREATEST(last_seen_at, ?) WHERE id = ?",
                Timestamp.from(now), guest.playerId());
    }

    public void collect(Instant now, Instant cutoff) {
        Timestamp deadline = Timestamp.from(now);
        Timestamp inactive = Timestamp.from(cutoff);
        // Old, already expired credentials were deliberately left unlinked during the migration.
        db.update("DELETE FROM guest_sessions WHERE player_id IS NULL AND expires_at <= ?", deadline);
        List<UUID> ids = db.queryForList("""
                SELECT p.id FROM players p
                WHERE EXISTS (SELECT 1 FROM guest_sessions s WHERE s.player_id = p.id AND s.expires_at <= ?)
                   OR (p.member_id IS NULL AND p.last_seen_at <= ?
                       AND NOT EXISTS (SELECT 1 FROM guest_sessions s WHERE s.player_id = p.id))
                ORDER BY p.id FOR UPDATE OF p SKIP LOCKED
                """, UUID.class, deadline, inactive);
        if (ids.isEmpty()) return;
        // Bind one PostgreSQL UUID array so a large cleanup cannot exceed the parameter limit.
        UUID[] locked = ids.toArray(UUID[]::new);
        db.update("DELETE FROM guest_sessions WHERE player_id = ANY (?) AND expires_at <= ?", locked, deadline);
        db.update("""
                DELETE FROM players p WHERE p.id = ANY (?) AND p.member_id IS NULL AND p.last_seen_at <= ?
                AND NOT EXISTS (SELECT 1 FROM guest_sessions s WHERE s.player_id = p.id)
                """, locked, inactive);
    }
}
