package com.KimZo2.Back.domain.roomlogic.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record MoveAck(UUID roomId, boolean ok, LogicCode code, long appliedSeq, long serverTs, long version,
                      Long requestedSeq, Double x, Double y) {
    public MoveAck(UUID roomId, boolean ok, LogicCode code, long appliedSeq, long serverTs, long version) {
        this(roomId, ok, code, appliedSeq, serverTs, version, null, null, null);
    }
}
