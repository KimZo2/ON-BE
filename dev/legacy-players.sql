-- Optional offline fallback for the local 2.0 server. Point its search_path at on_legacy,public.
-- A compatibility view preserves the public player ID without renaming any credential.
BEGIN;
CREATE SCHEMA IF NOT EXISTS on_legacy;
CREATE OR REPLACE VIEW on_legacy.guest_sessions AS
SELECT COALESCE(s.player_id, s.id) AS id, s.token_hash,
       COALESCE(p.nickname, s.nickname) AS nickname, COALESCE(p.avatar, s.avatar) AS avatar, s.expires_at
FROM public.guest_sessions s LEFT JOIN public.players p ON p.id = s.player_id
WHERE s.expires_at > CURRENT_TIMESTAMP AND p.member_id IS NULL;
CREATE OR REPLACE FUNCTION on_legacy.insert_guest() RETURNS trigger LANGUAGE plpgsql AS $insert$
BEGIN
    INSERT INTO public.guest_sessions (id, token_hash, nickname, avatar, expires_at)
    VALUES (NEW.id, NEW.token_hash, NEW.nickname, NEW.avatar, NEW.expires_at);
    RETURN NEW;
END
$insert$;
CREATE OR REPLACE TRIGGER insert_guest INSTEAD OF INSERT ON on_legacy.guest_sessions
FOR EACH ROW EXECUTE FUNCTION on_legacy.insert_guest();
COMMIT;
