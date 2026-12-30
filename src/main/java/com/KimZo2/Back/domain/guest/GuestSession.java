package com.KimZo2.Back.domain.guest;

import java.time.Instant;
import java.util.UUID;

/** An authenticated credential and its current display profile. Never serialize this as an API response. */
public record GuestSession(UUID sessionId, UUID playerId, String nickname, int avatar, Instant expiresAt) {
}
