package com.KimZo2.Back.domain.study;

import java.util.Map;

public record RoomLayout(
        String layoutId,
        int capacity,
        double width,
        double height,
        double spawnX,
        double spawnY,
        String spawnDirection,
        double accessRadius,
        boolean enforceFullRestLimit,
        Map<Integer, SeatPoint> seats
) {
    public record SeatPoint(int seatId, double x, double y, double accessX, double accessY) {}

    public RoomLayout {
        seats = Map.copyOf(seats);
    }

    public boolean near(int seatId, double x, double y) {
        SeatPoint seat = seats.get(seatId);
        if (seat == null) return false;
        return Math.hypot(x - seat.accessX(), y - seat.accessY()) <= accessRadius;
    }

    public boolean inBounds(double x, double y) {
        return Double.isFinite(x) && Double.isFinite(y)
                && x >= 0 && y >= 0 && x <= width && y <= height;
    }
}
