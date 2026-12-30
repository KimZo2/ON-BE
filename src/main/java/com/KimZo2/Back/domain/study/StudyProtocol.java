package com.KimZo2.Back.domain.study;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.UUID;

public final class StudyProtocol {
    private StudyProtocol() {}

    public enum State { FREE, FOCUS, PAUSED, HELD }
    public record Command(String action, String requestId, Integer seatId, String goal, Boolean showTime, Boolean showGoal, Long settingsVersion) {}
    public record Me(UUID userId, Integer seatId, State state, long todayMs, long roomMs, String goal,
                     boolean showTime, boolean showGoal, long settingsVersion, Long holdUntil, Long confirmUntil, Long pausedAt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Seat(int seatId, UUID userId, State state, Long roomMs, String goal) {}

    public record Reply(UUID roomId, String requestId, String code, long version, long serverNow, Me me, List<Seat> seats) {}
    public record Update(UUID roomId, long version, long serverNow, List<Seat> seats) {}
}
