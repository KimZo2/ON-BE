package com.KimZo2.Back.domain.study;

import com.KimZo2.Back.domain.roomlogic.repository.PositionRepository;
import com.KimZo2.Back.domain.room.dto.JoinResult;
import com.KimZo2.Back.domain.room.dto.RoomPosResponseDTO;
import com.KimZo2.Back.global.util.KeyFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.ZSetOperations;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import com.KimZo2.Back.domain.roomparticipation.RoomConnections;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.domain.study.StudyProtocol.Command;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import java.time.Clock;
import java.time.ZoneOffset;

import java.time.Instant;
import java.util.UUID;

import static com.KimZo2.Back.domain.study.StudyProtocol.State.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class StudyRoomTest {
    private static final long START = Instant.parse("2026-12-30T14:59:59Z").toEpochMilli();

    @Test
    void koreaMidnightSeparatesTodayWhileRoomVisitContinues() {
        var store = mock(StudyStore.class);
        UUID id = UUID.randomUUID();
        var player = participant("one");
        player.sit(1, START);
        final long afterMidnight = START + 1500;
        player.checkpoint(id, afterMidnight, store);
        verify(store).save(new StudyRoom.Checkpoint(id, StudyRoom.day(afterMidnight), 500, 1500, afterMidnight));
        assertThat(player.todayTime(afterMidnight)).isEqualTo(500);
        assertThat(player.roomTime(afterMidnight)).isEqualTo(1500);
        player.pause(afterMidnight);
        assertThat(player.roomTime(afterMidnight + 600_000)).isEqualTo(1500);
    }

    @Test
    void tenMinuteHoldAndFullRoomConfirmationUseExactDeadlines() {
        var room = new StudyRoom();
        UUID user = UUID.randomUUID();
        var resting = participant("resting");
        resting.sit(1, START);
        resting.pause(START);
        room.participants.put(user, resting);
        long eligible = START + 1_800_000;
        assertThat(room.expireSeats(eligible)).isEmpty();
        for (int i = 2; i <= 40; i++) {
            var filling = participant("filling-" + i);
            filling.sit(i, START);
            room.participants.put(UUID.randomUUID(), filling);
        }
        assertThat(room.expireSeats(eligible - 1)).isEmpty();
        assertThat(room.expireSeats(eligible)).containsExactly(user);
        assertThat(resting.confirm).isEqualTo(eligible + 180_000);
        assertThat(room.expireSeats(eligible + 179_999)).isEmpty();
        resting.keep(eligible + 179_999);
        assertThat(resting.paused).isEqualTo(START);
        long next = eligible + 179_999 + 1_800_000;
        assertThat(room.expireSeats(next - 1)).isEmpty();
        assertThat(room.expireSeats(next)).containsExactly(user);
        assertThat(room.expireSeats(next + 180_000)).containsExactly(user);
        assertThat(resting.state).isEqualTo(FREE);
        resting.sit(1, next);
        resting.stand(next);
        assertThat(room.expireSeats(next + 599_999)).isEmpty();
        assertThat(resting.state).isEqualTo(HELD);
        assertThat(room.expireSeats(next + 600_000)).containsExactly(user);
        assertThat(resting.seat).isNull();
        assertThat(resting.state).isEqualTo(FREE);
    }

    @Test
    void friendRoomDisablesFullRoomRestEvictionWhileKeepingTenMinuteHoldAndCapacityBounds() {
        var seats = new java.util.LinkedHashMap<Integer, RoomLayout.SeatPoint>();
        for (int i = 1; i <= 4; i++) {
            seats.put(i, new RoomLayout.SeatPoint(i, 100 * i, 100, 100 * i, 100));
        }
        var friendLayout = new RoomLayout("club-solo-v1-4", 4, 880, 672, 200, 200, "down", 80, false, seats);
        var room = new StudyRoom(friendLayout);
        UUID restingId = UUID.randomUUID();
        var resting = participant("resting");
        resting.sit(1, START);
        resting.pause(START);
        room.participants.put(restingId, resting);
        for (int i = 2; i <= 4; i++) {
            var p = participant("p-" + i);
            p.sit(i, START);
            room.participants.put(UUID.randomUUID(), p);
        }
        // Full room after 30+ minutes must NOT trigger confirmation or eviction in a friend room.
        assertThat(room.expireSeats(START + 3_600_000)).isEmpty();
        assertThat(resting.state).isEqualTo(PAUSED);
        assertThat(resting.confirm).isNull();
        assertThat(resting.seat).isEqualTo(1);

        // 10-minute stand hold still expires normally.
        resting.stand(START + 3_600_000);
        assertThat(room.expireSeats(START + 3_600_000 + 599_999)).isEmpty();
        assertThat(room.expireSeats(START + 3_600_000 + 600_000)).containsExactly(restingId);
        assertThat(resting.state).isEqualTo(FREE);
        assertThat(resting.seat).isNull();
    }

    @Test
    void newServiceRestoresOnlyTheStoredTotalWithoutSeatingOrChargingDowntime() {
        long restart = START + 20_000;
        var store = mock(StudyStore.class);
        var connections = mock(RoomConnections.class);
        UUID user = UUID.randomUUID(), room = UUID.randomUUID();
        when(store.today(user, StudyRoom.day(restart))).thenReturn(12_000L);
        when(store.version()).thenReturn(50L);
        when(connections.authorized("socket", room)).thenReturn(true);
        var clock = Clock.fixed(Instant.ofEpochMilli(restart), ZoneOffset.UTC);
        var service = new StudyService(clock, store, connections, mock(PositionRepository.class),
                mock(StringRedisTemplate.class), mock(SimpMessagingTemplate.class));
        var principal = new RoomPrincipal(user, "감자", 1, true, clock.instant().plusSeconds(30));
        var reply = service.command(room, principal, "socket",
                new Command("SYNC", UUID.randomUUID().toString(), null, null, null, null, null));
        assertThat(reply.me().state()).isEqualTo(FREE);
        assertThat(reply.me().todayMs()).isEqualTo(12_000);
        assertThat(reply.me().roomMs()).isZero();
        assertThat(reply.seats()).isEmpty();
        assertThat(reply.version()).isEqualTo(50);
        verify(store).discardRunning(user);
    }

    @Test
    void failedDisconnectCheckpointStopsTheClockBeforeSocketTakeover() {
        var store = mock(StudyStore.class);
        var connections = mock(RoomConnections.class);
        var positions = mock(PositionRepository.class);
        var redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ZSetOperations<String, String> grace = mock(ZSetOperations.class);
        var clock = mock(Clock.class);
        var now = new AtomicLong(START);
        when(clock.millis()).thenAnswer(ignored -> now.get());
        when(store.version()).thenAnswer(ignored -> 100L);
        when(redis.opsForZSet()).thenReturn(grace);
        UUID user = UUID.randomUUID(), room = UUID.randomUUID();
        var principal = new RoomPrincipal(user, "감자", 1, true, Instant.ofEpochMilli(START + 60_000));
        when(connections.authorized("old", room)).thenReturn(true);
        when(connections.authorized("new", room)).thenReturn(true);
        when(positions.snapshot(room, user, "old")).thenReturn(List.of(
                new RoomPosResponseDTO(user, "감자", 1, 1843.52, 284, "down", 1, false, false, 1)));
        var service = new StudyService(clock, store, connections, positions, redis, mock(SimpMessagingTemplate.class));
        var sit = new Command("SIT", UUID.randomUUID().toString(), 1, null, null, null, null);
        assertThat(service.command(room, principal, "old", sit).code()).isEqualTo("OK");

        long disconnected = now.addAndGet(500);
        var frozen = new StudyRoom.Checkpoint(user, StudyRoom.day(START), 500, 500, null);
        when(grace.score(KeyFactory.roomMeta(room) + ":grace", user.toString()))
                .thenReturn((double) (disconnected + 60_000));
        doThrow(new DataAccessResourceFailureException("injected disconnect checkpoint failure"))
                .doNothing().when(store).save(frozen);
        service.disconnected(room, user, "old", new JoinResult(JoinResult.JoinStatus.OK, 1));

        now.addAndGet(450);
        service.joined(room, user, "new", new JoinResult(JoinResult.JoinStatus.ALREADY, 1));
        var sync = new Command("SYNC", UUID.randomUUID().toString(), null, null, null, null, null);
        var resumed = service.command(room, principal, "new", sync).me();
        assertThat(resumed.state()).isEqualTo(FOCUS);
        assertThat(resumed.roomMs()).isEqualTo(500);
        assertThat(resumed.todayMs()).isEqualTo(500);
        now.addAndGet(20);
        assertThat(service.command(room, principal, "new", sync).me().todayMs()).isEqualTo(520);
        verify(store, times(2)).save(frozen);
    }

    private StudyRoom.Participant participant(String session) {
        return new StudyRoom.Participant(session, StudyRoom.day(START), 0);
    }
}
