-- One fictional member for the local OAuth fixture. No room is pre-created.
INSERT INTO members (id, provider, provider_id, nickname, role, agreement, avatar)
VALUES ('7641300b-ac7f-4b18-9dfd-50d40c9b263c', 'github', 'on-local-1', '로컬감자', 'USER', false, 1)
ON CONFLICT (id) DO NOTHING;
