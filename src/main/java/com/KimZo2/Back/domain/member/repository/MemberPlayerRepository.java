package com.KimZo2.Back.domain.member.repository;

import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class MemberPlayerRepository {
    private final JdbcTemplate db;

    public Optional<RoomPrincipal> principal(UUID memberId, Instant expiresAt) {
        return db.query("""
                SELECT id, nickname, avatar FROM players WHERE member_id = ? AND nickname IS NOT NULL
                """, (rs, row) -> new RoomPrincipal(rs.getObject(1, UUID.class),
                rs.getString(2), rs.getInt(3), false, expiresAt), memberId).stream().findFirst();
    }
}
