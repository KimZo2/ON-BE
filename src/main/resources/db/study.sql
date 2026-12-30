CREATE TABLE IF NOT EXISTS study_today (
    player_id uuid PRIMARY KEY REFERENCES players(id) ON DELETE CASCADE,
    study_day date NOT NULL,
    focused_ms bigint NOT NULL CHECK (focused_ms >= 0)
);
CREATE SEQUENCE IF NOT EXISTS study_event_version;
ALTER TABLE study_today ADD COLUMN IF NOT EXISTS started_at timestamptz;
