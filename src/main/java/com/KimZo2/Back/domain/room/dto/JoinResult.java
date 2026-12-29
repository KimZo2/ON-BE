package com.KimZo2.Back.domain.room.dto;

public record JoinResult(JoinStatus status, int count, String previousSession) {
    public JoinResult(JoinStatus status, int count) {
        this(status, count, null);
    }

    public enum JoinStatus {
        OK,
        ALREADY,
        FULL,
        CLOSED_OR_NOT_FOUND,
        ERROR
    }
}