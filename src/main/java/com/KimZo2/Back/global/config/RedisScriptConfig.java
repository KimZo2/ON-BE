package com.KimZo2.Back.global.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.util.List;

@Configuration
public class RedisScriptConfig {

    @Bean
    public DefaultRedisScript<Long> createRoomLua() {
        return new DefaultRedisScript<>("""
            -- name, metadata, active, hot, public, notification
            local id, ttl = ARGV[1], tonumber(ARGV[7])
            local owner = redis.call('GET', KEYS[1])
            if owner ~= id and (owner or ttl > 0) then return 0 end
            if redis.call('EXISTS', KEYS[2]) == 1 then
                -- A replay (including application restart) must not reset occupancy or extend expiry.
                if redis.call('HGET', KEYS[2], 'creatorId') ~= ARGV[4]
                    or redis.call('HGET', KEYS[2], 'visibility') ~= ARGV[3]
                    or redis.call('HGET', KEYS[2], 'roomName') ~= ARGV[2] then return 0 end
            else
                redis.call('HSET', KEYS[2], 'roomName', ARGV[2], 'visibility', ARGV[3],
                    'roomBackgroundImg', ARGV[6], 'roomMaximumPersonCnt', ARGV[5],
                    'roomCurrentPersonCnt', 0, 'peak', 0, 'creatorId', ARGV[4],
                    'createdAtMs', ARGV[8], 'lastActiveMs', ARGV[8], 'ttlSec', ttl,
                    'state', 'CREATED', 'active', 'true')
                if ttl > 0 then
                    redis.call('EXPIRE', KEYS[2], ttl)
                    redis.call('EXPIRE', KEYS[1], ttl)
                    if ttl > 600 then redis.call('SET', KEYS[6], '1', 'EX', ttl - 600) end
                end
            end
            if ttl == 0 then redis.call('SET', KEYS[1], id) end
            redis.call('SADD', KEYS[3], id)
            redis.call('ZADD', KEYS[4], 'NX', ARGV[8], id)
            if ARGV[3] == '0' then redis.call('ZADD', KEYS[5], ARGV[8], id) end
            return 1
            """, Long.class);
    }

    @Bean
    public DefaultRedisScript<List> joinRoomLua() {
        return new DefaultRedisScript<>("""
            -- meta, members, userRoom, presence, hot, nicknames, sessions, seen
            local uid, now, roomId = ARGV[1], ARGV[5], ARGV[7]
            if redis.call('HGET', KEYS[1], 'active') ~= 'true' then return {1, 0} end
            if ARGV[8] == '1' and redis.call('HGET', KEYS[1], 'visibility') ~= '0' then return {1, 0} end
            local count = tonumber(redis.call('HGET', KEYS[1], 'roomCurrentPersonCnt') or '0')
            local code = 4
            if redis.call('SISMEMBER', KEYS[2], uid) == 0 then
                local max = tonumber(redis.call('HGET', KEYS[1], 'roomMaximumPersonCnt') or '0')
                if count >= max then return {3, count} end
                redis.call('SADD', KEYS[2], uid)
                count = redis.call('HINCRBY', KEYS[1], 'roomCurrentPersonCnt', 1)
                code = 0
            end
            -- Replace the connection owner even for ALREADY, without taking another place.
            local previous = redis.call('HGET', KEYS[7], uid)
            redis.call('HSET', KEYS[7], uid, ARGV[6])
            redis.call('HSET', KEYS[6], uid, ARGV[2])
            redis.call('ZADD', KEYS[8], now, uid)
            redis.call('SET', KEYS[4], '1', 'EX', ARGV[3])
            redis.call('SET', KEYS[3], roomId, 'EX', ARGV[4])
            redis.call('ZADD', KEYS[5], now, roomId)
            return {code, count, previous or ''}
            """, List.class);
    }

    @Bean
    public DefaultRedisScript<List> userMoveLua() {
        String script = """
    -- KEYS:
    -- 1: kMembers
    -- 2: kPresence
    -- 3: kPos
    -- 4: kSeen
    -- 5: kHot
    -- 6: kSessions

    -- ARGV:
    -- 1: userId
    -- 2: sessionId
    -- 3: x
    -- 4: y
    -- 5: ts (server millis)
    -- 6: seq (client monotonic)
    -- 7: presenceTtlSec
    -- 8: roomId
    -- 9: direction
    -- 10: isMoving
    -- 11: nickname
    -- 12: avatar

    local userId   = ARGV[1]
    local session  = ARGV[2]
    local x        = ARGV[3]
    local y        = ARGV[4]
    local ts       = tonumber(ARGV[5])
    local seq      = tonumber(ARGV[6])
    local ttl      = tonumber(ARGV[7])
    local roomId    = ARGV[8]
    local direction = ARGV[9]
    local isMoving  = ARGV[10] or "false"
    local nickname  = ARGV[11]
    local avatar = ARGV[12]
    

    -- 1) member check
    if redis.call('HGET', KEYS[6], userId) ~= session or redis.call('SISMEMBER', KEYS[1], userId) == 0 then
        return {'NOT_MEMBER', 0}
    end

    -- 2) update presence
    redis.call('SET', KEYS[2], '1', 'EX', ttl)

    -- 3) upsert pos with seq freshness
    local field = userId
    local old = redis.call('HGET', KEYS[3], field)
    if old then
        -- old format: "nickname,x,y,ts,seq,direction,avatar,isMoving"
        local parts = {}
        for v in string.gmatch(old, '([^,]+)') do table.insert(parts, v) end
        local oldSeq = tonumber(parts[5]) or -1
        if seq <= oldSeq then
            -- stale; do not update pos, but still update seen/presence
            redis.call('ZADD', KEYS[4], ts, userId)
            if roomId and roomId ~= '' then
                redis.call('ZADD', KEYS[5], ts, roomId)
            end
            return {'STALE', oldSeq}
        end
    end

    local value = nickname .. ',' .. x .. ',' .. y .. ',' .. tostring(ts) .. ',' .. tostring(seq) .. ',' .. direction .. ',' .. avatar .. ',' .. isMoving
    redis.call('HSET', KEYS[3], field, value)

    -- 4) update seen
    redis.call('ZADD', KEYS[4], ts, userId)
    
    -- 5) update hot
    if roomId and roomId ~= '' then
        redis.call('ZADD', KEYS[5], ts, roomId)
    end

    return {'OK', seq}
    """;
        DefaultRedisScript<List> lua = new DefaultRedisScript<>();
        lua.setScriptText(script);
        lua.setResultType(List.class);
        return lua;
    }

    @Bean
    public DefaultRedisScript<Long> cleanupUserLua() {
        return new DefaultRedisScript<>("""
            -- members, pos, metadata, seen, userRoom, nicknames, sessions
            local uid, roomId, session, cutoff = ARGV[1], ARGV[2], ARGV[3], tonumber(ARGV[4])
            if session ~= '' then
                if redis.call('HGET', KEYS[7], uid) ~= session then return 0 end
            else
                -- A ping or reconnect may have arrived since the scheduler read the sorted set.
                local seen = redis.call('ZSCORE', KEYS[4], uid)
                if not seen or tonumber(seen) > cutoff then return 0 end
            end
            if redis.call('SREM', KEYS[1], uid) == 0 then return 0 end
            redis.call('HDEL', KEYS[2], uid)
            redis.call('HDEL', KEYS[6], uid)
            redis.call('HDEL', KEYS[7], uid)
            redis.call('ZREM', KEYS[4], uid)
            if redis.call('EXISTS', KEYS[3]) == 1 then
                redis.call('HINCRBY', KEYS[3], 'roomCurrentPersonCnt', -1)
            end
            if redis.call('GET', KEYS[5]) == roomId then redis.call('DEL', KEYS[5]) end
            return 1
            """, Long.class);
    }

    @Bean
    public DefaultRedisScript<Long> deleteRoomLua() {
        String script = """
                -- KEYS:
                -- 1: rooms:{roomId}
                -- 2: rooms:{roomId}:members
                -- 3: rooms:{roomId}:pos
                -- 4: rooms:{roomId}:seen
                -- 5: rooms:active_list
                -- 6: rooms:hot:zset
                -- 7: rooms:public:zset
                -- 8: rooms:{roomId}:nicknames
                -- 9: rooms:notify:{roomId}
                -- 10: rooms:{roomId}:sessions
                -- ARGV:
                -- 1: roomId

                -- Delete room-related data
                redis.call('del', KEYS[1]) -- room meta
                redis.call('del', KEYS[2]) -- room members
                redis.call('del', KEYS[3]) -- room positions
                redis.call('del', KEYS[4]) -- room seen users
                redis.call('DEL', KEYS[8]) -- nicknames
                redis.call('DEL', KEYS[9]) -- notify
                redis.call('DEL', KEYS[10]) -- session owners

                -- Remove room from sorted sets
                redis.call('SREM', KEYS[5], ARGV[1]) -- rooms:active_list
                redis.call('ZREM', KEYS[6], ARGV[1]) -- rooms:hot
                redis.call('ZREM', KEYS[7], ARGV[1]) -- rooms:public

                return 1
                """;
        DefaultRedisScript<Long> lua = new DefaultRedisScript<>();
        lua.setScriptText(script);
        lua.setResultType(Long.class);
        return lua;
    }
}
