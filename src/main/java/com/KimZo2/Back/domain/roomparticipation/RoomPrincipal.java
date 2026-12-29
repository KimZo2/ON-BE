package com.KimZo2.Back.domain.roomparticipation;

import com.KimZo2.Back.domain.guest.GuestSession;
import com.KimZo2.Back.global.entity.Member;

import java.security.Principal;
import java.time.Instant;
import java.util.UUID;

public record RoomPrincipal(UUID id, String nickname, int avatar, boolean guest, Instant expiresAt)
        implements Principal {
    public static RoomPrincipal guest(GuestSession session) {
        return new RoomPrincipal(session.getId(), session.getNickname(), session.getAvatar(), true, session.getExpiresAt());
    }

    public static RoomPrincipal member(Member member, Instant expiresAt) {
        return new RoomPrincipal(member.getId(), member.getNickname(), member.getAvatar(), false, expiresAt);
    }

    @Override
    public String getName() {
        return id.toString();
    }

    public boolean expired() {
        return !expiresAt.isAfter(Instant.now());
    }
}
