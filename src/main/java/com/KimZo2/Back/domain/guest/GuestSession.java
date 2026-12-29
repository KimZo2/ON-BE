package com.KimZo2.Back.domain.guest;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "guest_sessions", indexes = @Index(columnList = "expires_at"))
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class GuestSession {
    @Id @GeneratedValue @Getter
    private UUID id;
    @Column(nullable = false, unique = true, length = 64)
    private String tokenHash;
    @Getter @Column(nullable = false)
    private String nickname;
    @Getter @Column(nullable = false)
    private int avatar;
    @Getter @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    GuestSession(String tokenHash, String nickname, int avatar, Instant expiresAt) {
        this.tokenHash = tokenHash;
        this.nickname = nickname;
        this.avatar = avatar;
        this.expiresAt = expiresAt;
    }
}
