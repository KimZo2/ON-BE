package com.KimZo2.Back.domain.roomlogic.repository;

import com.KimZo2.Back.domain.room.dto.RoomPosResponseDTO;
import com.KimZo2.Back.domain.roomlogic.dto.LogicCode;
import com.KimZo2.Back.domain.roomlogic.dto.MoveCommand;
import com.KimZo2.Back.domain.roomparticipation.RoomPrincipal;
import com.KimZo2.Back.global.util.KeyFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

import java.util.*;

@Repository
@RequiredArgsConstructor
public class PositionRepositoryImpl implements PositionRepository {
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<List> userMoveLua;
    private final DefaultRedisScript<List> snapshotLua;
    private final ObjectMapper mapper;
    @Value("${app.room.session.presence-ttl-seconds:120}") private int presenceTtl;
    @Value("${app.room.session.userroom-ttl-seconds:360}") private int roomTtl;

    @Override
    public MoveResult move(UUID roomId, RoomPrincipal user, String sessionId, MoveCommand cmd, long now) {
        List<?> res = redis.execute(userMoveLua, List.of(KeyFactory.roomMeta(roomId),
                        KeyFactory.presence(roomId, user.id(), sessionId), KeyFactory.userRoom(user.id()), KeyFactory.roomHot()),
                user.getName(), sessionId, Long.toString(now), cmd.seq().toString(),
                cmd.x().toString(), cmd.y().toString(), cmd.direction(), cmd.isMoving().toString(),
                Boolean.toString(cmd.jumping()), user.nickname(), Integer.toString(user.avatar()),
                Integer.toString(presenceTtl), roomId.toString(), Integer.toString(roomTtl));
        if (res == null) return new MoveResult(LogicCode.ERROR, 0, null, false);
        return new MoveResult(LogicCode.valueOf(res.getFirst().toString()), ((Number) res.get(1)).longValue(),
                res.size() > 2 ? parse(res.get(2)) : null, res.size() > 3 && ((Number) res.get(3)).intValue() == 1);
    }

    private RoomPosResponseDTO parse(Object value) {
        // Pre-upgrade CSV entries are converted by membership.lua when their owner returns.
        if (!(value instanceof String raw) || !raw.startsWith("{")) return null;
        try {
            return mapper.readValue(raw, RoomPosResponseDTO.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid stored position", e);
        }
    }

    @Override
    public List<RoomPosResponseDTO> snapshot(UUID roomId, UUID userId, String sessionId) {
        List<?> positions = redis.execute(snapshotLua, List.of(KeyFactory.roomMeta(roomId),
                KeyFactory.roomMembers(roomId), KeyFactory.roomPos(roomId)), roomId.toString(), userId.toString(), sessionId);
        if (positions == null || positions.contains("DENIED")) return null;
        return positions.stream().map(this::parse).filter(Objects::nonNull).toList();
    }

    @Override
    public List<RoomPosResponseDTO> current(UUID roomId, Map<UUID, Long> versions) {
        List<Object> ids = versions.keySet().stream().map(id -> (Object) id.toString()).toList();
        return redis.opsForHash().multiGet(KeyFactory.roomPos(roomId), ids).stream()
                .map(this::parse).filter(Objects::nonNull)
                .filter(pos -> Objects.equals(versions.get(pos.userId()), pos.version())).toList();
    }
}
