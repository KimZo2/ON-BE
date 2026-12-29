package com.KimZo2.Back.domain.roomlogic.dto;

import java.util.UUID;

public record MoveAck(UUID roomId, boolean ok, LogicCode code, long appliedSeq, long serverTs, long version) {}
