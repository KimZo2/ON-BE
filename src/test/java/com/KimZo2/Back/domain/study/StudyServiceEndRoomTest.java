package com.KimZo2.Back.domain.study;

import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.room.dto.RoomPosResponseDTO;
import com.KimZo2.Back.domain.roomlogic.repository.PositionRepository;
import com.KimZo2.Back.domain.roomparticipation.RoomConnections;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.study.StudyProtocol.Command;
import com.KimZo2.Back.domain.study.StudyProtocol.State;
import com.KimZo2.Back.domain.study.StudyRoom.Checkpoint;
import com.KimZo2.Back.global.util.KeyFactory;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StudyServiceEndRoomTest {

    @Test
    void endRoomIsolatesGenerationsAndRecoversPerParticipantSettlementFailureOnTick() {
        AtomicLong nowMs = new AtomicLong(Instant.parse("2027-01-01T01:00:00Z").toEpochMilli());
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
        };

        StudyStore store = mock(StudyStore.class);
        RoomConnections connections = mock(RoomConnections.class);
        PositionRepository positions = mock(PositionRepository.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        SimpMessagingTemplate messages = mock(SimpMessagingTemplate.class);

        when(redis.opsForHash()).thenReturn(hashOps);
        when(hashOps.get(anyString(), eq("layoutId"))).thenReturn("club-solo-v1-4");
        when(store.today(any(), any())).thenReturn(0L);
        when(store.version()).thenReturn(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);

        RoomLayout layout = new RoomLayout(
                "club-solo-v1-4", 4, 1000, 1000, 100, 100, "down", 96, false,
                Map.of(
                        1, new RoomLayout.SeatPoint(1, 100, 100, 100, 100),
                        2, new RoomLayout.SeatPoint(2, 200, 100, 200, 100),
                        3, new RoomLayout.SeatPoint(3, 300, 100, 300, 100)
                )
        );
        RoomLayouts layouts = new RoomLayouts(Map.of("club-solo-v1-4", layout));
        StudyService service = new StudyService(clock, store, connections, positions, redis, messages, layouts);

        UUID roomId = UUID.randomUUID();
        UUID m1 = UUID.randomUUID();
        UUID m2 = UUID.randomUUID();

        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        UUID userC = UUID.randomUUID();
        Instant farFuture = Instant.parse("2099-01-01T00:00:00Z");
        RoomPrincipal principalA = new RoomPrincipal(userA, "A", 1, true, farFuture);
        RoomPrincipal principalB = new RoomPrincipal(userB, "B", 1, true, farFuture);
        RoomPrincipal principalC = new RoomPrincipal(userC, "C", 1, true, farFuture);

        when(connections.authorized(anyString(), eq(roomId))).thenReturn(true);
        when(connections.meetingIdOf("sessA")).thenReturn(m1);
        when(connections.meetingIdOf("sessB")).thenReturn(m1);
        when(connections.meetingIdOf("sessC")).thenReturn(m2);

        when(positions.snapshot(eq(roomId), eq(userA), eq("sessA")))
                .thenReturn(List.of(new RoomPosResponseDTO(userA, "A", 1, 100, 100, "up", 1, false, false, 1)));
        when(positions.snapshot(eq(roomId), eq(userB), eq("sessB")))
                .thenReturn(List.of(new RoomPosResponseDTO(userB, "B", 1, 200, 100, "up", 1, false, false, 1)));
        when(positions.snapshot(eq(roomId), eq(userC), eq("sessC")))
                .thenReturn(List.of(new RoomPosResponseDTO(userC, "C", 1, 300, 100, "up", 1, false, false, 1)));

        // A and B sit in M1; C sits in M2
        assertThat(service.command(roomId, principalA, "sessA",
                new Command("SIT", UUID.randomUUID().toString(), 1, null, null, null, null)).code()).isEqualTo("OK");
        assertThat(service.command(roomId, principalB, "sessB",
                new Command("SIT", UUID.randomUUID().toString(), 2, null, null, null, null)).code()).isEqualTo("OK");
        assertThat(service.command(roomId, principalC, "sessC",
                new Command("SIT", UUID.randomUUID().toString(), 3, null, null, null, null)).code()).isEqualTo("OK");

        // Advance 10 seconds -> M1 ends at settleAtMs
        long settleAtMs = nowMs.addAndGet(10_000L);

        // Inject DB failure ONLY for userA's settlement save; userB must still settle immediately!
        AtomicBoolean failUserAOnce = new AtomicBoolean(true);
        AtomicReference<Checkpoint> savedA = new AtomicReference<>();
        AtomicReference<Checkpoint> savedB = new AtomicReference<>();
        doAnswer(invocation -> {
            Checkpoint cp = invocation.getArgument(0);
            if (cp.user().equals(userA) && cp.started() == null) {
                if (failUserAOnce.compareAndSet(true, false)) {
                    throw new QueryTimeoutException("simulated settlement failure for userA");
                }
                savedA.set(cp);
            } else if (cp.user().equals(userB) && cp.started() == null) {
                savedB.set(cp);
            }
            return null;
        }).when(store).save(any(Checkpoint.class));

        service.endRoom(roomId, m1, settleAtMs);

        // B settled immediately at settleAtMs (10s), A deferred, C (M2) untouched and still seated!
        assertThat(savedB.get()).isNotNull();
        assertThat(savedB.get().today()).isEqualTo(10_000L);
        assertThat(savedA.get()).isNull();
        assertThat(service.seated(roomId, userA)).isFalse();
        assertThat(service.seated(roomId, userB)).isFalse();
        assertThat(service.seated(roomId, userC)).isTrue();

        // Advance another 5 seconds (now = settleAtMs + 5s) and run tick():
        // Redis membership only contains userC (M2). userA's fenced pendingStop (10s, NOT 15s!) is flushed!
        nowMs.addAndGet(5_000L);
        when(redis.execute(any(DefaultRedisScript.class), anyList(), any()))
                .thenReturn(List.of(userC.toString(), "sessC"));
        service.tick();

        assertThat(savedA.get()).isNotNull();
        assertThat(savedA.get().today()).isEqualTo(10_000L);
        assertThat(savedA.get().started()).isNull();
        assertThat(service.seated(roomId, userC)).isTrue();
        var syncC = service.command(roomId, principalC, "sessC",
                new Command("SYNC", UUID.randomUUID().toString(), null, null, null, null, null));
        assertThat(syncC.me().state()).isEqualTo(State.FOCUS);
        assertThat(syncC.me().seatId()).isEqualTo(3);
    }

    @Test
    void seatedRedisFailureDoesNotCorruptSettlementAndResyncsBeforeNextMove() {
        AtomicLong nowMs = new AtomicLong(Instant.parse("2027-01-01T01:00:00Z").toEpochMilli());
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
        };

        StudyStore store = mock(StudyStore.class);
        RoomConnections connections = mock(RoomConnections.class);
        PositionRepository positions = mock(PositionRepository.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        @SuppressWarnings("unchecked")
        SetOperations<String, String> setOps = mock(SetOperations.class);
        SimpMessagingTemplate messages = mock(SimpMessagingTemplate.class);

        when(redis.opsForHash()).thenReturn(hashOps);
        when(redis.opsForSet()).thenReturn(setOps);
        when(hashOps.get(anyString(), eq("layoutId"))).thenReturn("club-solo-v1-4");
        when(store.today(any(), any())).thenReturn(0L);
        when(store.version()).thenReturn(1L, 2L, 3L, 4L, 5L);

        RoomLayout layout = new RoomLayout(
                "club-solo-v1-4", 4, 1000, 1000, 100, 100, "down", 96, false,
                Map.of(1, new RoomLayout.SeatPoint(1, 100, 100, 100, 100))
        );
        StudyService service = new StudyService(clock, store, connections, positions, redis, messages,
                new RoomLayouts(Map.of("club-solo-v1-4", layout)));

        UUID roomId = UUID.randomUUID();
        UUID userA = UUID.randomUUID();
        String seatedKey = KeyFactory.roomSeated(roomId);
        RoomPrincipal principalA = new RoomPrincipal(userA, "A", 1, true, Instant.parse("2099-01-01T00:00:00Z"));

        when(connections.authorized("sessA", roomId)).thenReturn(true);
        when(positions.snapshot(roomId, userA, "sessA"))
                .thenReturn(List.of(new RoomPosResponseDTO(userA, "A", 1, 100, 100, "up", 1, false, false, 1)));

        // Redis fails during SIT -> SIT still succeeds and settles PG cleanly, room marked dirty.
        when(setOps.add(seatedKey, userA.toString())).thenThrow(new QueryTimeoutException("redis down"))
                .thenReturn(1L);
        var sitReply = service.command(roomId, principalA, "sessA",
                new Command("SIT", UUID.randomUUID().toString(), 1, null, null, null, null));
        assertThat(sitReply.code()).isEqualTo("OK");
        assertThat(service.seated(roomId, userA)).isTrue();
        verify(store, times(1)).save(any(Checkpoint.class));

        // On next move after Redis recovers, ensureSeatedSynced immediately reconciles :seated!
        when(setOps.members(seatedKey)).thenReturn(Set.of());
        service.ensureSeatedSynced(roomId);
        verify(setOps, times(2)).add(seatedKey, userA.toString());

        // Fresh StudyService (simulating JVM restart) clears stale :seated on reconnect (joined).
        StudyService restarted = new StudyService(clock, store, connections, positions, redis, messages,
                new RoomLayouts(Map.of("club-solo-v1-4", layout)));
        restarted.joined(roomId, userA, "sessA-new", new JoinResult(JoinResult.JoinStatus.ALREADY, 1), null);
        verify(setOps).remove(seatedKey, userA.toString());
    }

    @Test
    void staleSeatedMemberNotInActiveParticipantsIsRemovedOnRecoveryAndTick() {
        AtomicLong nowMs = new AtomicLong(Instant.parse("2027-01-01T01:00:00Z").toEpochMilli());
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
        };

        StudyStore store = mock(StudyStore.class);
        RoomConnections connections = mock(RoomConnections.class);
        PositionRepository positions = mock(PositionRepository.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        @SuppressWarnings("unchecked")
        SetOperations<String, String> setOps = mock(SetOperations.class);
        SimpMessagingTemplate messages = mock(SimpMessagingTemplate.class);

        when(redis.opsForHash()).thenReturn(hashOps);
        when(redis.opsForSet()).thenReturn(setOps);
        when(hashOps.get(anyString(), eq("layoutId"))).thenReturn("club-solo-v1-4");
        when(store.today(any(), any())).thenReturn(0L);
        when(store.version()).thenReturn(1L, 2L, 3L, 4L, 5L, 6L, 7L);

        RoomLayout layout = new RoomLayout(
                "club-solo-v1-4", 4, 1000, 1000, 100, 100, "down", 96, false,
                Map.of(
                        1, new RoomLayout.SeatPoint(1, 100, 100, 100, 100),
                        2, new RoomLayout.SeatPoint(2, 200, 100, 200, 100)
                )
        );
        StudyService service = new StudyService(clock, store, connections, positions, redis, messages,
                new RoomLayouts(Map.of("club-solo-v1-4", layout)));

        UUID roomId = UUID.randomUUID();
        UUID otherRoomId = UUID.randomUUID();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        String seatedKey = KeyFactory.roomSeated(roomId);
        String otherSeatedKey = KeyFactory.roomSeated(otherRoomId);
        Instant farFuture = Instant.parse("2099-01-01T00:00:00Z");
        RoomPrincipal principalB = new RoomPrincipal(userB, "B", 1, true, farFuture);

        when(connections.authorized("sessB", roomId)).thenReturn(true);
        when(positions.snapshot(roomId, userB, "sessB"))
                .thenReturn(List.of(new RoomPosResponseDTO(userB, "B", 1, 200, 100, "up", 1, false, false, 1)));

        // Case 1: After restart, userA reconnects (ALREADY), syncSeated(false) fails -> room marked dirty while active==null.
        when(setOps.remove(seatedKey, userA.toString()))
                .thenThrow(new QueryTimeoutException("redis down"))
                .thenReturn(1L);
        service.joined(roomId, userA, "sessA", new JoinResult(JoinResult.JoinStatus.ALREADY, 1), null);

        // User B sits in the same room -> active != null, active.participants only has B (not A).
        when(setOps.add(seatedKey, userB.toString())).thenReturn(1L);
        assertThat(service.command(roomId, principalB, "sessB",
                new Command("SIT", UUID.randomUUID().toString(), 2, null, null, null, null)).code()).isEqualTo("OK");

        // Redis recovers with both stale userA and valid userB in :seated.
        when(setOps.members(seatedKey)).thenReturn(Set.of(userA.toString(), userB.toString()));
        service.ensureSeatedSynced(roomId);

        // Stale userA MUST be removed from Redis :seated, while userB stays untouched and otherRoom is untouched.
        verify(setOps, times(2)).remove(seatedKey, userA.toString());
        verify(setOps, never()).remove(seatedKey, userB.toString());
        verify(redis, never()).delete(otherSeatedKey);
    }

    @Test
    void emptyRoomDirtySeatedKeyRetriesDeleteUntilRedisRecoversViaEnsureAndTick() {
        AtomicLong nowMs = new AtomicLong(Instant.parse("2027-01-01T01:00:00Z").toEpochMilli());
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
        };

        StudyStore store = mock(StudyStore.class);
        RoomConnections connections = mock(RoomConnections.class);
        PositionRepository positions = mock(PositionRepository.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        @SuppressWarnings("unchecked")
        SetOperations<String, String> setOps = mock(SetOperations.class);
        SimpMessagingTemplate messages = mock(SimpMessagingTemplate.class);

        when(redis.opsForHash()).thenReturn(hashOps);
        when(redis.opsForSet()).thenReturn(setOps);
        when(hashOps.get(anyString(), eq("layoutId"))).thenReturn("club-solo-v1-4");
        when(store.today(any(), any())).thenReturn(0L);
        when(store.version()).thenReturn(1L, 2L, 3L, 4L, 5L);

        RoomLayout layout = new RoomLayout(
                "club-solo-v1-4", 4, 1000, 1000, 100, 100, "down", 96, false,
                Map.of(1, new RoomLayout.SeatPoint(1, 100, 100, 100, 100))
        );
        StudyService service = new StudyService(clock, store, connections, positions, redis, messages,
                new RoomLayouts(Map.of("club-solo-v1-4", layout)));

        UUID roomA = UUID.randomUUID();
        UUID roomB = UUID.randomUUID();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        String seatedKeyA = KeyFactory.roomSeated(roomA);
        String seatedKeyB = KeyFactory.roomSeated(roomB);

        // Room A: joined() after restart fails syncSeated(false) while active==null -> dirtySeatedRooms has roomA.
        when(setOps.remove(seatedKeyA, userA.toString())).thenThrow(new QueryTimeoutException("redis down"));
        service.joined(roomA, userA, "sessA", new JoinResult(JoinResult.JoinStatus.ALREADY, 1), null);

        // First ensureSeatedSynced fails while Redis is still down -> must NOT drop dirty flag!
        when(redis.delete(seatedKeyA))
                .thenThrow(new QueryTimeoutException("redis still down"))
                .thenReturn(true);
        service.ensureSeatedSynced(roomA);
        // Second ensureSeatedSynced after Redis recovers MUST delete seatedKeyA!
        service.ensureSeatedSynced(roomA);
        verify(redis, times(2)).delete(seatedKeyA);
        // Third call is a no-op because dirty flag is now cleared.
        service.ensureSeatedSynced(roomA);
        verify(redis, times(2)).delete(seatedKeyA);

        // Room B: userB sits, then endRoom empties roomB while Redis remove fails -> tick() cleans up orphan dirty room!
        RoomPrincipal principalB = new RoomPrincipal(userB, "B", 1, true, Instant.parse("2099-01-01T00:00:00Z"));
        when(connections.authorized("sessB", roomB)).thenReturn(true);
        when(positions.snapshot(roomB, userB, "sessB"))
                .thenReturn(List.of(new RoomPosResponseDTO(userB, "B", 1, 100, 100, "up", 1, false, false, 1)));
        when(setOps.add(seatedKeyB, userB.toString())).thenReturn(1L);
        assertThat(service.command(roomB, principalB, "sessB",
                new Command("SIT", UUID.randomUUID().toString(), 1, null, null, null, null)).code()).isEqualTo("OK");

        when(setOps.remove(seatedKeyB, userB.toString())).thenThrow(new QueryTimeoutException("redis down"));
        service.endRoom(roomB, null, nowMs.addAndGet(5_000L));

        // Redis recovers -> tick() MUST delete seatedKeyB even though rooms.get(roomB) == null!
        when(redis.delete(seatedKeyB)).thenReturn(true);
        service.tick();
        verify(redis, times(1)).delete(seatedKeyB);
    }

    @Test
    void departedAndMeetingIsolatedEndRoomRemoveStaleSeatedWhileKeepingActiveSitter() {
        AtomicLong nowMs = new AtomicLong(Instant.parse("2027-01-01T01:00:00Z").toEpochMilli());
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(nowMs.get()); }
        };

        StudyStore store = mock(StudyStore.class);
        RoomConnections connections = mock(RoomConnections.class);
        PositionRepository positions = mock(PositionRepository.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        @SuppressWarnings("unchecked")
        SetOperations<String, String> setOps = mock(SetOperations.class);
        SimpMessagingTemplate messages = mock(SimpMessagingTemplate.class);

        when(redis.opsForHash()).thenReturn(hashOps);
        when(redis.opsForSet()).thenReturn(setOps);
        when(hashOps.get(anyString(), eq("layoutId"))).thenReturn("club-solo-v1-4");
        when(store.today(any(), any())).thenReturn(0L);
        when(store.version()).thenReturn(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);

        RoomLayout layout = new RoomLayout(
                "club-solo-v1-4", 4, 1000, 1000, 100, 100, "down", 96, false,
                Map.of(
                        1, new RoomLayout.SeatPoint(1, 100, 100, 100, 100),
                        2, new RoomLayout.SeatPoint(2, 200, 100, 200, 100),
                        3, new RoomLayout.SeatPoint(3, 300, 100, 300, 100)
                )
        );
        StudyService service = new StudyService(clock, store, connections, positions, redis, messages,
                new RoomLayouts(Map.of("club-solo-v1-4", layout)));

        UUID roomId = UUID.randomUUID();
        UUID m1 = UUID.randomUUID();
        UUID m2 = UUID.randomUUID();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        UUID userC = UUID.randomUUID();
        String seatedKey = KeyFactory.roomSeated(roomId);
        Instant farFuture = Instant.parse("2099-01-01T00:00:00Z");

        when(connections.authorized(anyString(), eq(roomId))).thenReturn(true);
        when(connections.meetingIdOf("sessA")).thenReturn(m1);
        when(connections.meetingIdOf("sessB")).thenReturn(m1);
        when(connections.meetingIdOf("sessC")).thenReturn(m2);
        when(positions.snapshot(roomId, userA, "sessA"))
                .thenReturn(List.of(new RoomPosResponseDTO(userA, "A", 1, 100, 100, "up", 1, false, false, 1)));
        when(positions.snapshot(roomId, userB, "sessB"))
                .thenReturn(List.of(new RoomPosResponseDTO(userB, "B", 1, 200, 100, "up", 1, false, false, 1)));
        when(positions.snapshot(roomId, userC, "sessC"))
                .thenReturn(List.of(new RoomPosResponseDTO(userC, "C", 1, 300, 100, "up", 1, false, false, 1)));
        when(setOps.add(eq(seatedKey), any(String[].class))).thenReturn(1L);

        assertThat(service.command(roomId, new RoomPrincipal(userA, "A", 1, true, farFuture), "sessA",
                new Command("SIT", UUID.randomUUID().toString(), 1, null, null, null, null)).code()).isEqualTo("OK");
        assertThat(service.command(roomId, new RoomPrincipal(userB, "B", 1, true, farFuture), "sessB",
                new Command("SIT", UUID.randomUUID().toString(), 2, null, null, null, null)).code()).isEqualTo("OK");
        assertThat(service.command(roomId, new RoomPrincipal(userC, "C", 1, true, farFuture), "sessC",
                new Command("SIT", UUID.randomUUID().toString(), 3, null, null, null, null)).code()).isEqualTo("OK");

        // 1. userA departs while Redis remove fails -> userA is gone from active.participants, room marked dirty.
        when(setOps.remove(seatedKey, userA.toString()))
                .thenThrow(new QueryTimeoutException("redis down"))
                .thenReturn(1L);
        service.departed(new JoinResult(JoinResult.JoinStatus.OK, 2, null, null, null,
                List.of(new JoinResult.Departure(roomId, userA.toString(), 2L))), false);

        // Redis recovers -> ensureSeatedSynced removes stale userA while preserving B and C.
        when(setOps.members(seatedKey)).thenReturn(Set.of(userA.toString(), userB.toString(), userC.toString()));
        service.ensureSeatedSynced(roomId);
        verify(setOps, times(2)).remove(seatedKey, userA.toString());

        // 2. endRoom(M1) frees userB while Redis remove fails -> userC (M2) stays seated.
        when(setOps.remove(seatedKey, userB.toString()))
                .thenThrow(new QueryTimeoutException("redis down"))
                .thenReturn(1L);
        service.endRoom(roomId, m1, nowMs.addAndGet(5_000L));

        when(setOps.members(seatedKey)).thenReturn(Set.of(userB.toString(), userC.toString()));
        service.ensureSeatedSynced(roomId);
        verify(setOps, times(2)).remove(seatedKey, userB.toString());
        verify(setOps, never()).remove(seatedKey, userC.toString());

        // 3. userC stands up -> no one seated in active.participants; if Redis remove failed, ensureSeatedSynced deletes key.
        when(setOps.remove(seatedKey, userC.toString())).thenThrow(new QueryTimeoutException("redis down"));
        assertThat(service.command(roomId, new RoomPrincipal(userC, "C", 1, true, farFuture), "sessC",
                new Command("STAND", UUID.randomUUID().toString(), null, null, null, null, null)).code()).isEqualTo("OK");

        when(redis.delete(seatedKey)).thenReturn(true);
        service.ensureSeatedSynced(roomId);
        verify(redis, times(1)).delete(seatedKey);
    }
}
