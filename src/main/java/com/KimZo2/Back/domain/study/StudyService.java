package com.KimZo2.Back.domain.study;

import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.roomlogic.repository.PositionRepository;
import com.KimZo2.Back.domain.roomparticipation.RoomConnections;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.study.StudyProtocol.*;
import com.KimZo2.Back.domain.study.StudyRoom.Participant;
import com.KimZo2.Back.global.util.KeyFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.*;

@Service
@Slf4j
public class StudyService {
    private final Clock clock;
    private final StudyStore store;
    private final RoomConnections connections;
    private final PositionRepository positions;
    private final StringRedisTemplate redis;
    private final SimpMessagingTemplate messages;
    private final RoomLayouts layouts;

    @Autowired
    public StudyService(Clock clock, StudyStore store, RoomConnections connections, PositionRepository positions,
                        StringRedisTemplate redis, SimpMessagingTemplate messages, RoomLayouts layouts) {
        this.clock = clock;
        this.store = store;
        this.connections = connections;
        this.positions = positions;
        this.redis = redis;
        this.messages = messages;
        this.layouts = layouts;
    }

    StudyService(Clock clock, StudyStore store, RoomConnections connections, PositionRepository positions,
                 StringRedisTemplate redis, SimpMessagingTemplate messages) {
        this(clock, store, connections, positions, redis, messages, new RoomLayouts(Map.of()));
    }

    // The simple broker has one application owner. Membership, move and study commands
    // share this monitor so a concurrent switch or move cannot invalidate a seat claim.
    private final Map<UUID, StudyRoom> rooms = new HashMap<>();
    private final Set<UUID> dirtySeatedRooms = new HashSet<>();
    private static final int REQUEST_HISTORY = 128;
    private static final DefaultRedisScript<List> MEMBERSHIP = new DefaultRedisScript<>("""
            local room = KEYS[1]
            if redis.call('HGET', room, 'active') ~= 'true' then return {} end
            local entries = {}
            for _, user in ipairs(redis.call('SMEMBERS', room .. ':members')) do
                if redis.call('HEXISTS', room .. ':pos', user) == 1
                    and redis.call('GET', 'users:' .. user .. ':rooms') == ARGV[1] then
                    local session = redis.call('HGET', room .. ':sessions', user)
                    if session then
                        table.insert(entries, user)
                        table.insert(entries, session)
                    elseif redis.call('ZSCORE', room .. ':grace', user) then
                        table.insert(entries, user)
                        table.insert(entries, '')
                    end
                end
            end
            return entries
            """, List.class);

    public synchronized Reply command(UUID room, RoomPrincipal user, String session, Command cmd) {
        if (!user.guest() || !connections.authorized(session, room)) return null;
        long now = clock.millis();
        retireOtherRoom(room, user.id(), now);
        var active = rooms.computeIfAbsent(room, ignored -> new StudyRoom(resolveLayout(room)));
        UUID sessionMeetingId = connections.meetingIdOf(session);
        var player = active.participants.computeIfAbsent(user.id(),
                ignored -> restore(user.id(), session, sessionMeetingId, now));
        if (!session.equals(player.session)) return null;
        if (sessionMeetingId != null && player.meetingId == null) {
            player.meetingId = sessionMeetingId;
        }

        publishExpirations(room, active, now);
        UUID request = requestId(cmd.requestId());
        if (request == null || !valid(cmd, active.layout.capacity())) {
            return reply(room, active, user.id(), request == null ? null : cmd.requestId(), "INVALID", now);
        }
        if ("SYNC".equals(cmd.action())) return reply(room, active, user.id(), cmd.requestId(), "OK", now);
        var previous = player.processed.get(request);
        if (previous != null) {
            String code = previous.command().equals(cmd) ? previous.code() : "INVALID";
            if ("SETTINGS".equals(cmd.action()) && "OK".equals(code) && previous.settingsVersion() != player.settingsVersion)
                code = "STALE";
            return reply(room, active, user.id(), cmd.requestId(), code, now);
        }

        String code = apply(room, user.id(), active, player, cmd, now);
        player.processed.put(request, new StudyRoom.Processed(cmd, code, player.settingsVersion));
        if (player.processed.size() > REQUEST_HISTORY) player.processed.remove(player.processed.keySet().iterator().next());
        if ("OK".equals(code)) {
            syncSeated(room, user.id(), isSeatedState(player));
            var expired = active.expireSeats(now);
            expired.forEach(id -> syncSeated(room, id, isSeatedState(active.participants.get(id))));
            publish(room, active, now);
            expired.stream().filter(id -> !id.equals(user.id())).forEach(id -> notifyPlayer(room, active, id, now));
        }
        return reply(room, active, user.id(), cmd.requestId(), code, now);
    }

    private Participant restore(UUID user, String session, UUID meetingId, long now) {
        // A new process starts with empty seats. A persisted start marker is never elapsed time.
        store.discardRunning(user);
        var day = StudyRoom.day(now);
        var player = new Participant(session, day, store.today(user, day));
        player.meetingId = meetingId;
        player.settingsVersion = store.version();
        return player;
    }

    private String apply(UUID room, UUID user, StudyRoom active, Participant p, Command cmd, long now) {
        switch (cmd.action()) {
            case "SIT" -> {
                Integer seat = cmd.seatId();
                if (active.participants.values().stream().anyMatch(other -> other != p && seat.equals(other.seat)))
                    return "TAKEN";
                if (p.seat != null && (!seat.equals(p.seat) || p.state != State.HELD)) return "INVALID";
                var snapshot = positions.snapshot(room, user, p.session);
                if (snapshot == null) return "INVALID";
                boolean near = snapshot.stream().anyMatch(pos -> user.equals(pos.userId())
                        && !pos.jumping() && active.layout.near(seat, pos.x(), pos.y()));
                if (!near) return "TOO_FAR";
                p.startFocus(user, seat, now, store);
            }
            case "PAUSE" -> {
                if (p.state != State.FOCUS) return "INVALID";
                p.stopFocus(user, now, store);
                p.pause(now);
            }
            case "RESUME" -> {
                if (p.state != State.PAUSED) return "INVALID";
                p.startFocus(user, p.seat, now, store);
            }
            case "STAND" -> {
                if (p.state != State.FOCUS && p.state != State.PAUSED) return "INVALID";
                p.stopFocus(user, now, store);
                p.stand(now);
            }
            case "SETTINGS" -> {
                if (!Objects.equals(cmd.settingsVersion(), p.settingsVersion)) return "STALE";
                p.settingsVersion = store.version();
                p.goal = cmd.goal();
                p.showTime = cmd.showTime();
                p.showGoal = cmd.showGoal();
            }
            case "KEEP" -> {
                if (p.confirm == null) return "INVALID";
                p.keep(now);
            }
            case "RELEASE" -> {
                if (p.seat == null) return "INVALID";
                p.stopFocus(user, now, store);
                p.free();
            }
            default -> { return "INVALID"; }
        }
        return "OK";
    }

    public synchronized boolean seated(UUID room, UUID user) {
        var active = rooms.get(room);
        var p = active == null ? null : active.participants.get(user);
        return p != null && (p.state == State.FOCUS || p.state == State.PAUSED);
    }

    public synchronized UUID roomOf(UUID user) {
        return rooms.entrySet().stream().filter(entry -> entry.getValue().participants.containsKey(user))
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    private void retireOtherRoom(UUID room, UUID user, long now) {
        UUID previous = roomOf(user);
        if (previous != null && !previous.equals(room)) remove(previous, rooms.get(previous), user, now, true);
    }

    public synchronized void joined(UUID room, UUID user, String session, JoinResult result) {
        joined(room, user, session, result, null);
    }

    public synchronized void joined(UUID room, UUID user, String session, JoinResult result, UUID meetingId) {
        for (var departure : result.departures()) {
            var previous = rooms.get(departure.roomId());
            if (previous == null) continue;
            UUID id = UUID.fromString(departure.userId());
            boolean switched = id.equals(user) && !departure.roomId().equals(room);
            remove(departure.roomId(), previous, id, clock.millis(), switched);
        }
        retireOtherRoom(room, user, clock.millis());
        var active = rooms.get(room);
        if (active == null) {
            syncSeated(room, user, false);
            return;
        }
        var p = active.participants.get(user);
        if (p == null) {
            syncSeated(room, user, false);
            return;
        }
        long now = clock.millis();
        if (result.status() == JoinResult.JoinStatus.OK
                || (meetingId != null && !meetingId.equals(p.meetingId))) {
            remove(room, active, user, now, false);
            return;
        }
        if (!session.equals(p.session)) {
            if (p.session == null && p.state == State.FOCUS) p.startFocus(user, p.seat, now, store);
            p.session = session;
            if (meetingId != null) p.meetingId = meetingId;
            publish(room, active, now);
        }
        syncSeated(room, user, isSeatedState(p));
    }

    public synchronized void disconnected(UUID room, UUID user, String session, JoinResult result) {
        long now = clock.millis();
        departed(result, true);
        var active = rooms.get(room);
        if (active == null) return;
        var p = active.participants.get(user);
        if (p == null || !session.equals(p.session)) return;
        if (redis.opsForZSet().score(KeyFactory.roomMeta(room) + ":grace", user.toString()) == null) {
            remove(room, active, user, now, false);
            return;
        }
        // Fence elapsed time at the transport event before attempting any SQL.
        p.suspend(user, now);
        try {
            p.flushStop(store);
        } catch (DataAccessException failure) {
            log.warn("Study checkpoint deferred after disconnect in room {}", room, failure);
        }
        publish(room, active, now);
    }

    public synchronized void departed(JoinResult result, boolean settle) {
        long now = clock.millis();
        for (var departure : result.departures()) {
            var active = rooms.get(departure.roomId());
            if (active != null) remove(departure.roomId(), active, UUID.fromString(departure.userId()), now, settle);
        }
    }

    public synchronized void endRoom(UUID roomId, long settleAtMs) {
        endRoom(roomId, null, settleAtMs);
    }

    public synchronized void endRoom(UUID roomId, UUID meetingId, long settleAtMs) {
        var active = rooms.get(roomId);
        if (active == null) return;
        for (var entry : List.copyOf(active.participants.entrySet())) {
            UUID userId = entry.getKey();
            Participant p = entry.getValue();
            if (meetingId != null && p.meetingId != null && !meetingId.equals(p.meetingId)) {
                continue;
            }
            p.suspend(userId, settleAtMs);
            p.free();
            syncSeated(roomId, userId, false);
            try {
                p.flushStop(store);
                active.participants.remove(userId);
            } catch (DataAccessException failure) {
                log.warn("Study settlement deferred when ending room {} for user {}", roomId, userId, failure);
            }
        }
        if (active.participants.isEmpty()) {
            rooms.remove(roomId);
        }
    }

    private void remove(UUID room, StudyRoom active, UUID user, long now, boolean settle) {
        var p = active.participants.get(user);
        if (p == null) return;
        p.flushStop(store);
        if (settle) p.stopFocus(user, now, store);
        else if (p.since != null) store.discardRunning(user);
        active.participants.remove(user);
        syncSeated(room, user, false);
        publish(room, active, now);
        publishExpirations(room, active, now);
        if (active.participants.isEmpty()) rooms.remove(room);
    }

    @Scheduled(fixedDelay = 1000)
    public void tick() {
        connections.flushAllPendingAborts();
        List<UUID> ids;
        List<UUID> orphanDirty;
        synchronized (this) {
            ids = List.copyOf(rooms.keySet());
            orphanDirty = dirtySeatedRooms.stream()
                    .filter(id -> !rooms.containsKey(id))
                    .toList();
        }
        for (UUID id : ids) {
            synchronized (this) {
                var active = rooms.get(id);
                if (active == null) {
                    if (dirtySeatedRooms.contains(id)) {
                        clearSeatedRoom(id);
                    }
                    continue;
                }
                try {
                    reconcile(id, active, clock.millis());
                } catch (RuntimeException failure) {
                    log.warn("Could not reconcile study state in room {}", id, failure);
                }
            }
        }
        for (UUID id : orphanDirty) {
            synchronized (this) {
                if (!dirtySeatedRooms.contains(id)) continue;
                var active = rooms.get(id);
                if (active == null) {
                    clearSeatedRoom(id);
                } else {
                    syncSeatedRoom(id, active);
                }
            }
        }
    }

    private void reconcile(UUID room, StudyRoom active, long now) {
        for (var user : List.copyOf(active.participants.keySet())) {
            connections.flushPendingAbort(user);
        }
        List<?> entries = redis.execute(MEMBERSHIP, List.of(KeyFactory.roomMeta(room)), room.toString());
        if (entries == null) return;
        var sessions = new HashMap<String, String>();
        for (int i = 0; i < entries.size(); i += 2) {
            sessions.put(entries.get(i).toString(), entries.get(i + 1).toString());
        }
        for (var user : List.copyOf(active.participants.keySet())) {
            var p = active.participants.get(user);
            String expected = p.session == null ? "" : p.session;
            if (!expected.equals(sessions.get(user.toString()))) remove(room, active, user, now, false);
        }
        Set<UUID> reset = new LinkedHashSet<>();
        var checkpoints = new ArrayList<StudyRoom.Checkpoint>();
        active.participants.forEach((user, p) -> {
            p.flushStop(store);
            if (!StudyRoom.day(now).equals(p.day)) reset.add(user);
            if (reset.contains(user) || p.since != null && now - p.since >= StudyRoom.CHECKPOINT_MS)
                checkpoints.add(p.capture(user, now, p.since == null ? null : now));
        });
        if (!checkpoints.isEmpty()) {
            store.saveBatch(checkpoints);
            checkpoints.forEach(saved -> active.participants.get(saved.user()).saved(saved));
        }
        reset.addAll(active.expireSeats(now));
        syncSeatedRoom(room, active);
        if (!reset.isEmpty()) {
            publish(room, active, now);
            reset.forEach(user -> notifyPlayer(room, active, user, now));
        }
    }

    private void publishExpirations(UUID room, StudyRoom active, long now) {
        var changed = active.expireSeats(now);
        if (changed.isEmpty()) return;
        changed.forEach(id -> syncSeated(room, id, isSeatedState(active.participants.get(id))));
        publish(room, active, now);
        changed.forEach(user -> notifyPlayer(room, active, user, now));
    }

    private static boolean isSeatedState(Participant p) {
        return p != null && (p.state == State.FOCUS || p.state == State.PAUSED);
    }

    public synchronized void ensureSeatedSynced(UUID room) {
        if (!dirtySeatedRooms.contains(room)) return;
        var active = rooms.get(room);
        if (active == null) {
            clearSeatedRoom(room);
            return;
        }
        syncSeatedRoom(room, active);
    }

    private void syncSeated(UUID room, UUID user, boolean isSeated) {
        if (redis == null || redis.opsForSet() == null) return;
        try {
            String key = KeyFactory.roomSeated(room);
            if (isSeated) {
                redis.opsForSet().add(key, user.toString());
            } else {
                redis.opsForSet().remove(key, user.toString());
            }
        } catch (DataAccessException failure) {
            dirtySeatedRooms.add(room);
            log.warn("Study seated Redis sync deferred in room {} for user {}", room, user, failure);
        }
    }

    private void clearSeatedRoom(UUID room) {
        if (redis == null) return;
        try {
            redis.delete(KeyFactory.roomSeated(room));
            dirtySeatedRooms.remove(room);
        } catch (DataAccessException failure) {
            dirtySeatedRooms.add(room);
            log.warn("Study seated Redis clear deferred in room {}", room, failure);
        }
    }

    private void syncSeatedRoom(UUID room, StudyRoom active) {
        if (redis == null) return;
        Set<String> expected = new HashSet<>();
        for (var entry : active.participants.entrySet()) {
            if (isSeatedState(entry.getValue())) {
                expected.add(entry.getKey().toString());
            }
        }
        if (expected.isEmpty()) {
            clearSeatedRoom(room);
            return;
        }
        var setOps = redis.opsForSet();
        if (setOps == null) return;
        try {
            String key = KeyFactory.roomSeated(room);
            Set<String> current = setOps.members(key);
            if (current == null) current = Set.of();
            List<String> toAdd = new ArrayList<>();
            for (String uid : expected) {
                if (!current.contains(uid)) toAdd.add(uid);
            }
            if (!toAdd.isEmpty()) {
                setOps.add(key, toAdd.toArray(String[]::new));
            }
            List<String> toRemove = new ArrayList<>();
            for (String uid : current) {
                if (!expected.contains(uid)) toRemove.add(uid);
            }
            if (!toRemove.isEmpty()) {
                setOps.remove(key, toRemove.toArray(Object[]::new));
            }
            dirtySeatedRooms.remove(room);
        } catch (DataAccessException failure) {
            dirtySeatedRooms.add(room);
            log.warn("Study seated Redis reconcile deferred in room {}", room, failure);
        }
    }

    private void publish(UUID room, StudyRoom active, long now) {
        active.version = store.version();
        messages.convertAndSend("/topic/room/" + room + "/study",
                new Update(room, active.version, now, active.seats(now)));
    }

    private void notifyPlayer(UUID room, StudyRoom active, UUID user, long now) {
        String session = active.participants.get(user).session;
        if (session == null || !connections.authorized(session, room)) return;
        var headers = SimpMessageHeaderAccessor.create();
        headers.setSessionId(session);
        headers.setLeaveMutable(true);
        messages.convertAndSendToUser(session, "/queue/study", reply(room, active, user, null, "OK", now),
                headers.getMessageHeaders());
    }

    private Reply reply(UUID room, StudyRoom active, UUID user, String req, String code, long now) {
        if (active.version == 0) active.version = store.version();
        return new Reply(room, req, code, active.version, now, active.participants.get(user).me(user, now), active.seats(now));
    }

    private RoomLayout resolveLayout(UUID room) {
        var hashOps = redis.opsForHash();
        Object raw = hashOps == null ? null : hashOps.get(KeyFactory.roomMeta(room), "layoutId");
        return layouts.find(raw == null ? null : raw.toString()).orElseGet(layouts::schoolPublic);
    }

    private static boolean valid(Command cmd, int capacity) {
        if (cmd.action() == null || cmd.action().length() > 8) return false;
        boolean noSettings = cmd.goal() == null && cmd.showTime() == null && cmd.showGoal() == null
                && cmd.settingsVersion() == null;
        return switch (cmd.action()) {
            case "SIT" -> noSettings && cmd.seatId() != null && cmd.seatId() >= 1 && cmd.seatId() <= capacity;
            case "SETTINGS" -> cmd.seatId() == null && cmd.goal() != null && cmd.goal().length() <= 80
                    && cmd.showTime() != null && cmd.showGoal() != null && cmd.settingsVersion() != null;
            case "SYNC", "PAUSE", "RESUME", "STAND", "KEEP", "RELEASE" -> noSettings && cmd.seatId() == null;
            default -> false;
        };
    }

    private static UUID requestId(String value) {
        if (value == null || value.length() != 36) return null;
        try {
            var uuid = UUID.fromString(value);
            return uuid.toString().equalsIgnoreCase(value) ? uuid : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
