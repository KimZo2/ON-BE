-- Run in one transaction after the legacy members table and the local fixture exist.
-- Existing credentials stay valid only up to their original deadline.
CREATE TABLE IF NOT EXISTS guest_sessions (
    id uuid PRIMARY KEY,
    token_hash varchar(64) UNIQUE NOT NULL,
    nickname varchar(255) NOT NULL,
    avatar integer NOT NULL,
    expires_at timestamptz NOT NULL
);
LOCK TABLE members, guest_sessions IN SHARE ROW EXCLUSIVE MODE;
CREATE TABLE IF NOT EXISTS players (
    id uuid PRIMARY KEY,
    member_id uuid UNIQUE REFERENCES members(id),
    nickname varchar(255),
    avatar integer NOT NULL,
    last_seen_at timestamptz NOT NULL,
    CHECK (member_id IS NULL OR member_id = id),
    CHECK (member_id IS NOT NULL OR nickname IS NOT NULL)
);
LOCK TABLE players IN SHARE ROW EXCLUSIVE MODE;
ALTER TABLE guest_sessions ADD COLUMN IF NOT EXISTS player_id uuid;

-- Never merge two independent people because their IDs or display names happen to match.
DO $migration$
BEGIN
    IF EXISTS (
        SELECT 1 FROM guest_sessions s
        WHERE s.player_id IS NULL AND s.expires_at > CURRENT_TIMESTAMP AND
            (EXISTS (SELECT 1 FROM members m WHERE m.id = s.id)
             OR EXISTS (SELECT 1 FROM players p WHERE p.id = s.id))
    ) OR EXISTS (
        SELECT 1 FROM members m JOIN players p ON p.id = m.id
        WHERE p.member_id IS DISTINCT FROM m.id
    ) OR EXISTS (
        SELECT 1 FROM guest_sessions s LEFT JOIN players p ON p.id = s.player_id
        WHERE s.player_id IS NOT NULL AND (p.id IS NULL OR p.member_id IS NOT NULL)
    ) THEN
        RAISE EXCEPTION 'Ambiguous player identity, migration cancelled';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                   WHERE conrelid = 'guest_sessions'::regclass AND conname = 'guest_sessions_player_fk') THEN
        ALTER TABLE guest_sessions ADD CONSTRAINT guest_sessions_player_fk
            FOREIGN KEY (player_id) REFERENCES players(id) ON DELETE RESTRICT;
    END IF;
END
$migration$;

CREATE INDEX IF NOT EXISTS guest_sessions_player_idx ON guest_sessions(player_id);
CREATE INDEX IF NOT EXISTS guest_sessions_expiry_idx ON guest_sessions(expires_at);
CREATE INDEX IF NOT EXISTS players_inactive_idx ON players(last_seen_at) WHERE member_id IS NULL;

INSERT INTO players (id, member_id, nickname, avatar, last_seen_at)
SELECT id, id, nickname, COALESCE(avatar, 0), CURRENT_TIMESTAMP FROM members
ON CONFLICT (id) DO NOTHING;

-- Legacy sessions were issued for seven days. A backfill is not a visit.
INSERT INTO players (id, nickname, avatar, last_seen_at)
SELECT id, nickname, avatar, LEAST(CURRENT_TIMESTAMP, expires_at - INTERVAL '168 hours')
FROM guest_sessions WHERE player_id IS NULL AND expires_at > CURRENT_TIMESTAMP;
UPDATE guest_sessions SET player_id = id WHERE player_id IS NULL AND expires_at > CURRENT_TIMESTAMP;

-- OAuth creates a provisional member with a nullable nickname. Signup and avatar edits,
-- including writes by the old binary, must update its player in the very same transaction.
CREATE OR REPLACE FUNCTION sync_member_player() RETURNS trigger LANGUAGE plpgsql AS $sync$
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO players (id, member_id, nickname, avatar, last_seen_at)
        VALUES (NEW.id, NEW.id, NEW.nickname, COALESCE(NEW.avatar, 0), CURRENT_TIMESTAMP);
    ELSE
        UPDATE players SET nickname = NEW.nickname, avatar = COALESCE(NEW.avatar, 0)
        WHERE member_id = NEW.id;
    END IF;
    RETURN NEW;
END
$sync$;
CREATE OR REPLACE TRIGGER sync_member_player
AFTER INSERT OR UPDATE OF nickname, avatar ON members
FOR EACH ROW EXECUTE FUNCTION sync_member_player();
