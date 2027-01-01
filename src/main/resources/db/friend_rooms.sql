-- Idempotent migration for 4-1 friend rooms, invites, and meetings.
ALTER TABLE rooms ADD COLUMN IF NOT EXISTS access_mode varchar(32);
ALTER TABLE rooms ADD COLUMN IF NOT EXISTS owner_player_id uuid;
ALTER TABLE rooms ADD COLUMN IF NOT EXISTS layout_id varchar(64);
ALTER TABLE rooms ADD COLUMN IF NOT EXISTS default_minutes integer;
ALTER TABLE rooms ADD COLUMN IF NOT EXISTS retain_until timestamptz;
ALTER TABLE rooms ADD COLUMN IF NOT EXISTS idempotency_key varchar(64);

ALTER TABLE rooms ALTER COLUMN access_mode SET DEFAULT 'LEGACY_PUBLIC';

DO $friend_rooms$
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.columns
               WHERE table_schema = current_schema() AND table_name = 'rooms' AND column_name = 'room_time')
       AND EXISTS (SELECT 1 FROM information_schema.columns
                   WHERE table_schema = current_schema() AND table_name = 'rooms' AND column_name = 'is_private') THEN
        EXECUTE 'UPDATE rooms SET access_mode = ''PUBLIC_SCHOOL'' WHERE access_mode IS NULL AND room_time = 0 AND is_private = false';
        EXECUTE 'UPDATE rooms SET access_mode = ''LEGACY_PRIVATE'' WHERE access_mode IS NULL AND is_private = true';
    END IF;

    UPDATE rooms SET access_mode = 'LEGACY_PUBLIC' WHERE access_mode IS NULL;
    UPDATE rooms SET layout_id = 'school-public-v1'
    WHERE access_mode = 'PUBLIC_SCHOOL' AND layout_id IS NULL;

    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                   WHERE conrelid = 'rooms'::regclass AND conname = 'rooms_owner_player_fk') THEN
        ALTER TABLE rooms ADD CONSTRAINT rooms_owner_player_fk
            FOREIGN KEY (owner_player_id) REFERENCES players(id) ON DELETE SET NULL;
    END IF;

    IF EXISTS (SELECT 1 FROM information_schema.columns
               WHERE table_schema = current_schema() AND table_name = 'rooms' AND column_name = 'created_at')
       AND EXISTS (SELECT 1 FROM information_schema.columns
                   WHERE table_schema = current_schema() AND table_name = 'rooms' AND column_name = 'status') THEN
        EXECUTE 'CREATE INDEX IF NOT EXISTS rooms_friend_owner_idx ON rooms(owner_player_id, created_at DESC) WHERE access_mode = ''FRIEND_INVITE'' AND status = true';
    END IF;
END
$friend_rooms$;

CREATE UNIQUE INDEX IF NOT EXISTS rooms_friend_idempotency_uidx
    ON rooms(owner_player_id, idempotency_key)
    WHERE access_mode = 'FRIEND_INVITE' AND idempotency_key IS NOT NULL;

CREATE TABLE IF NOT EXISTS room_invites (
    id uuid PRIMARY KEY,
    room_id uuid NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    token_hash varchar(64) NOT NULL UNIQUE,
    token_ciphertext text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    revoked_at timestamptz
);

CREATE UNIQUE INDEX IF NOT EXISTS room_invites_active_room_uidx
    ON room_invites(room_id) WHERE revoked_at IS NULL;

CREATE TABLE IF NOT EXISTS room_meetings (
    id uuid PRIMARY KEY,
    room_id uuid NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    started_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL,
    ended_at timestamptz
);

CREATE UNIQUE INDEX IF NOT EXISTS room_meetings_active_room_uidx
    ON room_meetings(room_id) WHERE ended_at IS NULL;

CREATE INDEX IF NOT EXISTS room_meetings_active_ends_idx
    ON room_meetings(ends_at) WHERE ended_at IS NULL;

CREATE INDEX IF NOT EXISTS rooms_friend_retain_idx
    ON rooms(retain_until) WHERE access_mode = 'FRIEND_INVITE' AND retain_until IS NOT NULL;

CREATE TABLE IF NOT EXISTS room_owner_recovery_codes (
    id uuid PRIMARY KEY,
    room_id uuid NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    code_hash varchar(64) NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    revoked_at timestamptz,
    used_at timestamptz
);

CREATE UNIQUE INDEX IF NOT EXISTS room_owner_recovery_codes_active_room_uidx
    ON room_owner_recovery_codes(room_id)
    WHERE revoked_at IS NULL AND used_at IS NULL;

CREATE TABLE IF NOT EXISTS room_owner_recovery_operations (
    operation_id varchar(64) NOT NULL,
    requester_player_id uuid NOT NULL REFERENCES players(id) ON DELETE CASCADE,
    room_id uuid NOT NULL REFERENCES rooms(id) ON DELETE CASCADE,
    completed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (requester_player_id, operation_id)
);

CREATE INDEX IF NOT EXISTS room_owner_recovery_operations_expires_idx
    ON room_owner_recovery_operations(expires_at);
