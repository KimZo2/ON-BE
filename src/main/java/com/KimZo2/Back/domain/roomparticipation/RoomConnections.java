package com.KimZo2.Back.domain.roomparticipation;

import com.KimZo2.Back.domain.roomparticipation.repository.JoinRepository;
import com.KimZo2.Back.global.util.KeyFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Component
@Slf4j
@RequiredArgsConstructor
public class RoomConnections {
    public record Binding(UUID roomId, RoomPrincipal user, boolean leaving, UUID meetingId, UUID endedMeetingId) {
        public Binding(UUID roomId, RoomPrincipal user, boolean leaving) {
            this(roomId, user, leaving, null, null);
        }

        public Binding(UUID roomId, RoomPrincipal user, boolean leaving, UUID meetingId) {
            this(roomId, user, leaving, meetingId, null);
        }
    }
    private record PendingAbort(UUID targetRoomId, UUID previousRoomId, String attemptId) {}

    private final Map<String, Binding> joined = new ConcurrentHashMap<>();
    private final Map<UUID, PendingAbort> pendingAborts = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicInteger> inFlightJoins = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicLong> joinGenerations = new ConcurrentHashMap<>();
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> authorizedLua;
    private final JoinRepository joins;
    private final Clock clock;

    public void beginJoin(UUID userId) {
        if (userId == null) return;
        joinGenerations.computeIfAbsent(userId, ignored -> new AtomicLong()).incrementAndGet();
        inFlightJoins.computeIfAbsent(userId, ignored -> new AtomicInteger()).incrementAndGet();
    }

    public void endJoin(UUID userId) {
        if (userId == null) return;
        inFlightJoins.computeIfPresent(userId, (ignored, count) -> count.decrementAndGet() <= 0 ? null : count);
        joinGenerations.computeIfAbsent(userId, ignored -> new AtomicLong()).incrementAndGet();
    }

    public boolean isJoinInFlight(UUID userId) {
        if (userId == null) return false;
        AtomicInteger count = inFlightJoins.get(userId);
        return count != null && count.get() > 0;
    }

    private long joinGeneration(UUID userId) {
        if (userId == null) return 0L;
        AtomicLong gen = joinGenerations.get(userId);
        return gen == null ? 0L : gen.get();
    }

    public UUID roomOf(UUID userId) {
        if (userId == null) return null;
        for (Binding binding : joined.values()) {
            if (!binding.leaving() && binding.endedMeetingId() == null && binding.user().id().equals(userId)) {
                return binding.roomId();
            }
        }
        return null;
    }

    public void recordPendingAbort(UUID userId, UUID targetRoomId, UUID previousRoomId, String attemptId) {
        if (userId == null || targetRoomId == null || attemptId == null || attemptId.isBlank()) return;
        pendingAborts.put(userId, new PendingAbort(targetRoomId, previousRoomId, attemptId));
    }

    public boolean hasPendingAbort(UUID userId) {
        return userId != null && pendingAborts.containsKey(userId);
    }

    public void flushPendingAbort(UUID userId) {
        if (userId == null) return;
        PendingAbort pending = pendingAborts.get(userId);
        if (pending == null) return;
        joins.abortJoin(pending.targetRoomId(), userId, pending.attemptId(), clock.millis());
        pendingAborts.remove(userId, pending);
    }

    public void flushPendingAbortsForRoom(UUID roomId) {
        if (roomId == null) return;
        for (Map.Entry<UUID, PendingAbort> entry : List.copyOf(pendingAborts.entrySet())) {
            PendingAbort pending = entry.getValue();
            if (pending.previousRoomId() == null
                    || roomId.equals(pending.previousRoomId())
                    || roomId.equals(pending.targetRoomId())) {
                flushPendingAbort(entry.getKey());
            }
        }
    }

    public void flushAllPendingAborts() {
        for (UUID userId : List.copyOf(pendingAborts.keySet())) {
            try {
                flushPendingAbort(userId);
            } catch (DataAccessException e) {
                log.warn("Deferred join abort flush failed for user {}", userId, e);
            }
        }
    }

    public boolean joined(String sessionId) {
        Binding binding = joined.get(sessionId);
        return binding != null && authorized(sessionId, binding.roomId());
    }

    public boolean bound(String sessionId, UUID roomId, UUID userId) {
        Binding binding = joined.get(sessionId);
        return binding != null && binding.roomId().equals(roomId) && binding.user().id().equals(userId);
    }

    public boolean authorized(String sessionId, UUID roomId) {
        return authorized(sessionId, roomId, false);
    }

    public boolean authorized(String sessionId, UUID roomId, boolean expirationNotice) {
        Binding binding = joined.get(sessionId);
        if (binding == null || !binding.roomId().equals(roomId) || binding.leaving()
                || binding.endedMeetingId() != null || binding.user().expired()) return false;
        // Redis has already expired the metadata by the time the final notice is published.
        if (expirationNotice) return true;
        UUID userId = binding.user().id();
        if (isJoinInFlight(userId)) {
            throw new TransientDataAccessResourceException("Join transition in flight for user " + userId);
        }
        long genBefore = joinGeneration(userId);
        flushPendingAbort(userId);
        boolean ok = Long.valueOf(1).equals(redis.execute(authorizedLua, List.of(KeyFactory.roomMeta(roomId)),
                roomId.toString(), binding.user().getName(), sessionId));
        if (ok) return true;
        if (isJoinInFlight(userId)) {
            throw new TransientDataAccessResourceException("Join transition overlapped authorization for user " + userId);
        }
        if (hasPendingAbort(userId) || joinGeneration(userId) != genBefore) {
            flushPendingAbort(userId);
            if (isJoinInFlight(userId)) {
                throw new TransientDataAccessResourceException("Join transition in flight during recheck for user " + userId);
            }
            return Long.valueOf(1).equals(redis.execute(authorizedLua, List.of(KeyFactory.roomMeta(roomId)),
                    roomId.toString(), binding.user().getName(), sessionId));
        }
        return false;
    }

    public boolean authorizedForEndedMeeting(String sessionId, UUID roomId, UUID meetingId) {
        Binding binding = joined.get(sessionId);
        if (binding == null || !binding.roomId().equals(roomId) || binding.leaving() || binding.user().expired()) {
            return false;
        }
        return Objects.equals(binding.meetingId(), meetingId)
                && (binding.endedMeetingId() == null || binding.endedMeetingId().equals(meetingId));
    }

    public UUID meetingIdOf(String sessionId) {
        Binding binding = joined.get(sessionId);
        return binding == null ? null : binding.meetingId();
    }

    public boolean isFriendRoom(UUID roomId) {
        return "FRIEND_SOLO".equals(redis.opsForHash().get(KeyFactory.roomMeta(roomId), "roomKind"));
    }

    public void markMeetingEnded(UUID roomId, UUID meetingId) {
        joined.replaceAll((sessionId, binding) ->
                binding.roomId().equals(roomId)
                        && Objects.equals(binding.meetingId(), meetingId)
                        && !binding.leaving()
                        && binding.endedMeetingId() == null
                        ? new Binding(roomId, binding.user(), false, binding.meetingId(), meetingId)
                        : binding);
    }

    public void bind(String sessionId, UUID roomId, RoomPrincipal user) {
        bind(sessionId, roomId, user, null);
    }

    public void bind(String sessionId, UUID roomId, RoomPrincipal user, UUID meetingId) {
        joined.put(sessionId, new Binding(roomId, user, false, meetingId, null));
    }

    // The transport close event can run before the controller receives an explicit LEAVE.
    public void markLeaving(String sessionId, UUID roomId) {
        joined.computeIfPresent(sessionId, (key, binding) -> binding.roomId().equals(roomId)
                ? new Binding(roomId, binding.user(), true, binding.meetingId(), binding.endedMeetingId()) : binding);
    }

    public Binding remove(String sessionId, UUID roomId) {
        Binding binding = joined.get(sessionId);
        if (binding == null || !binding.roomId().equals(roomId)) return null;
        return joined.remove(sessionId, binding) ? binding : null;
    }

    public Binding remove(String sessionId) {
        return joined.remove(sessionId);
    }
}
