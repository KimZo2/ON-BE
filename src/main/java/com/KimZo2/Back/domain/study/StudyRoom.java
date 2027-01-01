package com.KimZo2.Back.domain.study;

import com.KimZo2.Back.domain.study.StudyProtocol.*;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

final class StudyRoom {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final int CAPACITY = 40;
    static final long CHECKPOINT_MS = 15_000;
    private static final long HOLD_MS = 600_000;
    private static final long REST_MS = 1_800_000;
    private static final long CONFIRM_MS = 180_000;

    final RoomLayout layout;
    final Map<UUID, Participant> participants = new LinkedHashMap<>();
    long version;

    StudyRoom() {
        this(SchoolDesks.layout());
    }

    StudyRoom(RoomLayout layout) {
        this.layout = layout;
    }

    static LocalDate day(long now) {
        return Instant.ofEpochMilli(now).atZone(SEOUL).toLocalDate();
    }

    List<Seat> seats(long now) {
        return participants.entrySet().stream().filter(entry -> entry.getValue().seat != null)
                .map(entry -> {
                    var p = entry.getValue();
                    return new Seat(p.seat, entry.getKey(), p.session == null && p.state == State.FOCUS ? State.PAUSED : p.state, p.showTime ? p.roomTime(now) : null,
                            p.showGoal ? p.goal : null);
                }).sorted(Comparator.comparingInt(Seat::seatId)).toList();
    }

    Set<UUID> expireSeats(long now) {
        Set<UUID> changed = new LinkedHashSet<>();
        participants.forEach((id, p) -> {
            if (p.hold != null && p.hold <= now) {
                p.free();
                changed.add(id);
            }
        });
        if (!layout.enforceFullRestLimit()) {
            return changed;
        }
        boolean full = seats(now).size() == layout.capacity();
        participants.forEach((id, p) -> {
            if (p.state != State.PAUSED) return;
            if (!full && p.confirm != null) {
                p.confirm = null;
                changed.add(id);
            } else if (full && p.confirm != null && p.confirm <= now) {
                p.free();
                changed.add(id);
            } else if (full && p.confirm == null && now >= p.nextCheck) {
                p.confirm = now + CONFIRM_MS;
                changed.add(id);
            }
        });
        return changed;
    }

    record Processed(Command command, String code, long settingsVersion) {}
    record Checkpoint(UUID user, LocalDate day, long today, long room, Long started) {}

    static final class Participant {
        String session;
        UUID meetingId;
        Integer seat;
        State state = State.FREE;
        Long hold;
        Long paused;
        long nextCheck;
        Long confirm;
        Long since;
        LocalDate day;
        long today;
        long room;
        String goal = "";
        boolean showTime;
        boolean showGoal;
        long settingsVersion;
        Checkpoint pendingStop;
        final Map<UUID, Processed> processed = new LinkedHashMap<>();

        Participant(String session, LocalDate day, long today) {
            this.session = session;
            this.day = day;
            this.today = today;
        }

        long elapsed(long now) {
            if (since == null) return 0;
            long midnight = day(now).atStartOfDay(SEOUL).toInstant().toEpochMilli();
            return Math.max(0, now - Math.max(midnight, since));
        }

        long roomTime(long now) {
            return room + (since == null ? 0 : Math.max(0, now - since));
        }

        long todayTime(long now) {
            return (day(now).equals(day) ? today : 0) + elapsed(now);
        }

        void checkpoint(UUID id, long now, StudyStore store) {
            if (since == null && day(now).equals(day)) return;
            save(id, now, store, since == null ? null : now);
        }

        private void save(UUID id, long now, StudyStore store, Long nextStart) {
            var checkpoint = capture(id, now, nextStart);
            store.save(checkpoint);
            saved(checkpoint);
        }

        Checkpoint capture(UUID user, long now, Long nextStart) {
            return new Checkpoint(user, day(now), todayTime(now), roomTime(now), nextStart);
        }

        void saved(Checkpoint checkpoint) {
            today = checkpoint.today();
            room = checkpoint.room();
            day = checkpoint.day();
            since = checkpoint.started();
        }

        void startFocus(UUID id, int expectedSeat, long now, StudyStore store) {
            flushStop(store);
            save(id, now, store, now);
            sit(expectedSeat, now);
        }

        void stopFocus(UUID id, long now, StudyStore store) {
            if (since != null) save(id, now, store, null);
        }

        void suspend(UUID id, long now) {
            session = null;
            if (since == null) return;
            pendingStop = capture(id, now, null);
            saved(pendingStop);
        }

        void flushStop(StudyStore store) {
            if (pendingStop == null) return;
            store.save(pendingStop);
            pendingStop = null;
        }

        void sit(int expectedSeat, long now) {
            seat = expectedSeat;
            state = State.FOCUS;
            since = now;
            hold = paused = confirm = null;
        }

        void pause(long now) {
            state = State.PAUSED;
            paused = now;
            nextCheck = now + REST_MS;
            since = hold = confirm = null;
        }

        void keep(long now) {
            confirm = null;
            nextCheck = now + REST_MS;
        }

        void stand(long now) {
            state = State.HELD;
            hold = now + HOLD_MS;
            since = paused = confirm = null;
        }

        void free() {
            state = State.FREE;
            seat = null;
            since = hold = paused = confirm = null;
        }

        Me me(UUID user, long now) {
            return new Me(user, seat, state, todayTime(now), roomTime(now), goal, showTime, showGoal, settingsVersion, hold, confirm, paused);
        }
    }
}
