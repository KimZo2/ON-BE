package com.KimZo2.Back.domain.study;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.UUID;
import java.util.List;

import com.KimZo2.Back.domain.study.StudyRoom.Checkpoint;

@Repository
@RequiredArgsConstructor
class StudyStore {
    private final JdbcTemplate db;

    long today(UUID user, LocalDate day) {
        return db.query("SELECT focused_ms FROM study_today WHERE player_id = ? AND study_day = ?",
                (row, index) -> row.getLong(1), user, day).stream().findFirst().orElse(0L);
    }

    private static final String UPSERT = """
            INSERT INTO study_today (player_id, study_day, focused_ms, started_at)
            SELECT id, ?, ?, ? FROM players WHERE id = ?
            ON CONFLICT (player_id) DO UPDATE
            SET study_day = EXCLUDED.study_day, focused_ms = EXCLUDED.focused_ms, started_at = EXCLUDED.started_at
            WHERE study_today.study_day <= EXCLUDED.study_day
            """;

    void save(Checkpoint checkpoint) {
        db.update(UPSERT, values(checkpoint));
    }

    void saveBatch(List<Checkpoint> checkpoints) {
        db.batchUpdate(UPSERT, checkpoints.stream().map(this::values).toList());
    }

    private Object[] values(Checkpoint checkpoint) {
        Long start = checkpoint.started();
        return new Object[] {checkpoint.day(), checkpoint.today(), start == null ? null : new Timestamp(start), checkpoint.user()};
    }

    void discardRunning(UUID user) {
        db.update("UPDATE study_today SET started_at = NULL WHERE player_id = ? AND started_at IS NOT NULL", user);
    }

    long version() {
        return db.queryForObject("SELECT nextval('study_event_version')", Long.class);
    }
}
