package com.KimZo2.Back.domain.roomlogic.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Set;

@JsonIgnoreProperties(ignoreUnknown = true)
public record MoveCommand(Double x, Double y, Long seq, String direction, Boolean isMoving, boolean jumping) {
    private static final Set<String> DIRECTIONS = Set.of("up", "down", "left", "right");

    public boolean valid(boolean guest) {
        return valid(guest ? 3120 : 16384, guest ? 992 : 16384);
    }

    public boolean valid(double maxWidth, double maxHeight) {
        return x != null && y != null && Double.isFinite(x) && Double.isFinite(y)
                && x >= 0 && y >= 0 && x <= maxWidth && y <= maxHeight
                && seq != null && seq >= 0 && seq <= 9_999_999_999_999L
                && direction != null && DIRECTIONS.contains(direction) && isMoving != null;
    }
}
