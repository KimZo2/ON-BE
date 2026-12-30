package com.KimZo2.Back.domain.roomparticipation;

import com.KimZo2.Back.domain.guest.GuestSession;

import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** A stable player identity. The authenticated socket, room binding and expiry task share this instance. */
public final class RoomPrincipal implements Principal {
    private final UUID id;
    private final String nickname;
    private final int avatar;
    private final boolean guest;
    private final UUID credential;
    private final Clock clock;
    private final Supplier<Optional<Instant>> reload;
    private volatile Instant deadline;

    public RoomPrincipal(UUID id, String nickname, int avatar, boolean guest, Instant expiresAt) {
        this(id, nickname, avatar, guest, expiresAt, null, Clock.systemUTC(), null);
    }

    private RoomPrincipal(UUID id, String nickname, int avatar, boolean guest, Instant expiresAt,
                          UUID credential, Clock clock, Supplier<Optional<Instant>> reload) {
        this.id = id;
        this.nickname = nickname;
        this.avatar = avatar;
        this.guest = guest;
        this.deadline = expiresAt;
        this.credential = credential;
        this.clock = clock;
        this.reload = reload;
    }

    public static RoomPrincipal guest(GuestSession session, Clock clock, Supplier<Optional<Instant>> reload) {
        return new RoomPrincipal(session.playerId(), session.nickname(), session.avatar(), true,
                session.expiresAt(), session.sessionId(), clock, reload);
    }

    public UUID id() { return id; }
    public String nickname() { return nickname; }
    public int avatar() { return avatar; }
    public boolean guest() { return guest; }

    @Override
    public String getName() {
        return id.toString();
    }

    public synchronized void renewed(UUID session, Instant end) {
        if (session.equals(credential) && end.isAfter(deadline)) deadline = end;
    }

    public Instant expiresAt() {
        return deadline;
    }

    public boolean expired() {
        if (deadline.isAfter(clock.instant())) return false;
        // A renewal may have committed between the handshake and registration of this socket.
        // Only re-check the exact credential at its old deadline, never on every movement.
        if (reload != null) reload.get().ifPresent(end -> renewed(credential, end));
        return !deadline.isAfter(clock.instant());
    }
}
