package com.KimZo2.Back.domain.study;

import com.KimZo2.Back.domain.room.dto.RoomPosResponseDTO;
import com.KimZo2.Back.domain.roomlogic.repository.PositionRepository;
import com.KimZo2.Back.domain.roomparticipation.RoomConnections;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.study.StudyProtocol.Command;
import com.KimZo2.Back.domain.study.StudyProtocol.State;
import com.KimZo2.Back.domain.study.StudyRoom.Checkpoint;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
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
}
