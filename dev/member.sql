-- One fictional member for the local OAuth fixture.
INSERT INTO members (id, provider, provider_id, nickname, role, agreement, avatar)
VALUES ('7641300b-ac7f-4b18-9dfd-50d40c9b263c', 'github', 'on-local-1', '로컬감자', 'USER', false, 1)
ON CONFLICT (id) DO NOTHING;

-- The local study room has no expiry. Preserve its ID and runtime across application restarts.
INSERT INTO rooms (id, created_at, creator_id, current_participants, is_private,
                   max_participants, name, room_time, room_type, status)
VALUES ('59e60b08-d70a-43c6-a719-5ed586aaf365', now(), '7641300b-ac7f-4b18-9dfd-50d40c9b263c',
        0, false, 40, '열린 자습실', 0, 1, true),
       ('ac210cad-5681-4149-8de2-085124214832', now(), '7641300b-ac7f-4b18-9dfd-50d40c9b263c',
        0, false, 40, '열린 자습실 2', 0, 1, true),
       ('a01adc58-f846-4e8d-94c6-33c55f21af63', now(), '7641300b-ac7f-4b18-9dfd-50d40c9b263c',
        0, false, 40, '열린 자습실 3', 0, 1, true)
ON CONFLICT (id) DO UPDATE SET max_participants = EXCLUDED.max_participants
WHERE rooms.max_participants <> EXCLUDED.max_participants AND rooms.room_time = 0;
