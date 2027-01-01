package com.KimZo2.Back.global.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
                if ttl == 0 then
                    -- Recreating a lost metadata hash must not rewind the room event counter.
                    local version = 0
                    for _, raw in ipairs(redis.call('HVALS', KEYS[2] .. ':pos')) do
                        if string.sub(raw, 1, 1) == '{' then
                            version = math.max(version, cjson.decode(raw).version or 0)
                        end
                    end
                    redis.call('HSET', KEYS[2], 'version', version)
                end
                if ttl > 0 then
                    redis.call('EXPIRE', KEYS[2], ttl)
                    redis.call('EXPIRE', KEYS[1], ttl)
                    if ttl > 600 then redis.call('SET', KEYS[6], '1', 'EX', ttl - 600) end
                end
            end
            if ttl == 0 then
                redis.call('SET', KEYS[1], id)
                redis.call('HSET', KEYS[2], 'roomMaximumPersonCnt', ARGV[5],
                    'roomCurrentPersonCnt', redis.call('SCARD', KEYS[2] .. ':members'))
            end
            redis.call('SADD', KEYS[3], id)
            redis.call('ZADD', KEYS[4], 'NX', ARGV[8], id)
            -- The school uses a separate map and DB-backed directory, outside the Phaser public index.
            if ttl == 0 then redis.call('ZREM', KEYS[5], id)
            elseif ARGV[3] == '0' then redis.call('ZADD', KEYS[5], ARGV[8], id) end
            return 1
            """, Long.class);
    }

    private String lua(String name) throws IOException {
        return new ClassPathResource("redis/" + name + ".lua").getContentAsString(StandardCharsets.UTF_8);
    }

    @Bean
    public DefaultRedisScript<Long> authorizedLua() throws IOException {
        return new DefaultRedisScript<>(lua("session") + """
            return ownsSession(KEYS[1], ARGV[1], ARGV[2], ARGV[3]) and 1 or 0
            """, Long.class);
    }

    @Bean
    public DefaultRedisScript<Long> pingLua() throws IOException {
        return new DefaultRedisScript<>(lua("session") + """
            if not ownsSession(KEYS[1], ARGV[1], ARGV[2], ARGV[3]) then return 0 end
            redis.call('SET', KEYS[2], '1', 'EX', ARGV[4])
            redis.call('ZADD', KEYS[3], ARGV[6], ARGV[2])
            redis.call('EXPIRE', KEYS[4], ARGV[5])
            return 1
            """, Long.class);
    }

    @Bean
    public DefaultRedisScript<List> snapshotLua() throws IOException {
        return new DefaultRedisScript<>(lua("session") + """
            if not ownsSession(KEYS[1], ARGV[1], ARGV[2], ARGV[3]) then return {'DENIED'} end
            local ids = redis.call('SMEMBERS', KEYS[2])
            return redis.call('HMGET', KEYS[3], unpack(ids))
            """, List.class);
    }

    @Bean
    public DefaultRedisScript<String> membershipLua() throws IOException {
        return new DefaultRedisScript<>(lua("session") + lua("position") + "\n" + lua("membership"), String.class);
    }

    @Bean
    public DefaultRedisScript<List> userMoveLua() throws IOException {
        return new DefaultRedisScript<>(lua("session") + lua("position") + "\n" + lua("move"), List.class);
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
                redis.call('DEL', KEYS[10], KEYS[1] .. ':grace', KEYS[1] .. ':moveBudget')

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

    @Bean
    public DefaultRedisScript<Long> purgeFriendRoomLua() {
        return new DefaultRedisScript<>("""
                -- KEYS[1]: rooms:{roomId}
                -- ARGV[1]: roomId
                -- ARGV[2]: expectedMeetingId ('' = unconditional, '__EMPTY__' = only if missing/empty, else exact match)
                local meta = KEYS[1]
                local rid = ARGV[1]
                local expected = ARGV[2] or ''
                if expected ~= '' then
                    local current = redis.call('HGET', meta, 'meetingId')
                    if expected == '__EMPTY__' then
                        if current and current ~= '' then return 0 end
                    else
                        if current ~= expected then return 0 end
                    end
                end
                local function clearUser(uid)
                    local sid = redis.call('HGET', meta .. ':sessions', uid)
                    if sid then
                        redis.call('DEL', 'presence:' .. rid .. ':' .. uid .. ':' .. sid)
                    end
                    if redis.call('GET', 'users:' .. uid .. ':rooms') == rid then
                        redis.call('DEL', 'users:' .. uid .. ':rooms')
                    end
                end
                for _, uid in ipairs(redis.call('SMEMBERS', meta .. ':members')) do
                    clearUser(uid)
                end
                for _, uid in ipairs(redis.call('HKEYS', meta .. ':sessions')) do
                    clearUser(uid)
                end
                redis.call('DEL',
                    meta,
                    meta .. ':members',
                    meta .. ':pos',
                    meta .. ':seen',
                    meta .. ':nicknames',
                    meta .. ':sessions',
                    meta .. ':grace',
                    meta .. ':moveBudget',
                    'rooms:notify:' .. rid
                )
                redis.call('SREM', 'rooms:active_list', rid)
                redis.call('ZREM', 'rooms:hot', rid)
                redis.call('ZREM', 'rooms:public', rid)
                return 1
                """, Long.class);
    }

    @Bean
    public DefaultRedisScript<String> ensureFriendRoomRuntimeLua() {
        return new DefaultRedisScript<>("""
                -- KEYS[1]: rooms:{roomId}
                -- ARGV: 1:roomId, 2:roomName, 3:maxParticipants, 4:creatorId, 5:createdAtMs, 6:nowMs,
                --       7:layoutId, 8:spawnX, 9:spawnY, 10:spawnDir, 11:expectedMeetingId (UUID or 'PENDING')
                local meta = KEYS[1]
                local rid = ARGV[1]
                local expected = ARGV[11]
                local active = redis.call('HGET', meta, 'active')
                local kind = redis.call('HGET', meta, 'roomKind')
                local curMeeting = redis.call('HGET', meta, 'meetingId')
                if active == 'true' and kind == 'FRIEND_SOLO' then
                    if curMeeting and curMeeting ~= '' and curMeeting ~= 'PENDING' and curMeeting ~= expected then
                        return 'CONFLICT:' .. curMeeting
                    end
                    if redis.call('HGET', meta, 'layoutId') == ARGV[7]
                        and redis.call('HGET', meta, 'roomMaximumPersonCnt') == ARGV[3] then
                        if expected == 'PENDING' then
                            if not curMeeting or curMeeting == '' then
                                redis.call('HSET', meta, 'meetingId', 'PENDING')
                            end
                            redis.call('HSET', meta, 'lastActiveMs', ARGV[6])
                        elseif not curMeeting or curMeeting == '' or curMeeting == 'PENDING' then
                            redis.call('HSET', meta, 'meetingId', expected)
                        end
                        redis.call('SADD', 'rooms:active_list', rid)
                        redis.call('ZADD', 'rooms:hot', 'NX', ARGV[5], rid)
                        redis.call('ZREM', 'rooms:public', rid)
                        return 'OK'
                    end
                end
                local count = redis.call('SCARD', meta .. ':members')
                redis.call('HSET', meta,
                    'roomName', ARGV[2],
                    'visibility', '1',
                    'roomBackgroundImg', '1',
                    'roomMaximumPersonCnt', ARGV[3],
                    'roomCurrentPersonCnt', count,
                    'peak', count,
                    'creatorId', ARGV[4],
                    'createdAtMs', ARGV[5],
                    'lastActiveMs', ARGV[6],
                    'ttlSec', '0',
                    'state', 'CREATED',
                    'active', 'true',
                    'roomKind', 'FRIEND_SOLO',
                    'layoutId', ARGV[7],
                    'spawnX', ARGV[8],
                    'spawnY', ARGV[9],
                    'spawnDir', ARGV[10],
                    'meetingId', expected
                )
                if redis.call('HEXISTS', meta, 'version') == 0 then
                    local version = 0
                    for _, raw in ipairs(redis.call('HVALS', meta .. ':pos')) do
                        if string.sub(raw, 1, 1) == '{' then
                            local ok, decoded = pcall(cjson.decode, raw)
                            if ok and decoded and decoded.version then
                                version = math.max(version, tonumber(decoded.version) or 0)
                            end
                        end
                    end
                    redis.call('HSET', meta, 'version', version)
                end
                redis.call('SADD', 'rooms:active_list', rid)
                redis.call('ZADD', 'rooms:hot', 'NX', ARGV[5], rid)
                redis.call('ZREM', 'rooms:public', rid)
                return 'OK'
                """, String.class);
    }

    @Bean
    public DefaultRedisScript<Long> stampFriendRoomMeetingLua() {
        return new DefaultRedisScript<>("""
                -- KEYS[1]: rooms:{roomId}
                -- ARGV[1]: meetingId
                local meta = KEYS[1]
                if redis.call('HGET', meta, 'active') ~= 'true' then return 0 end
                local cur = redis.call('HGET', meta, 'meetingId')
                if not cur or cur == '' or cur == 'PENDING' then
                    redis.call('HSET', meta, 'meetingId', ARGV[1])
                    return 1
                end
                return cur == ARGV[1] and 1 or 0
                """, Long.class);
    }

    @Bean
    public DefaultRedisScript<Long> ownerRecoveryRateLimitLua() {
        return new DefaultRedisScript<>("""
                -- KEYS[1]: rate:owner_recover:player:{playerId}
                -- KEYS[2]: rate:owner_recover:ip:{ipHash}
                -- ARGV[1]: playerLimit, ARGV[2]: ipLimit, ARGV[3]: windowSeconds
                local pLimit = tonumber(ARGV[1])
                local iLimit = tonumber(ARGV[2])
                local ttl = tonumber(ARGV[3])
                local pCount = tonumber(redis.call('GET', KEYS[1]) or '0')
                local iCount = tonumber(redis.call('GET', KEYS[2]) or '0')
                if pCount >= pLimit or iCount >= iLimit then
                    local pTtl = pCount >= pLimit and redis.call('TTL', KEYS[1]) or 0
                    local iTtl = iCount >= iLimit and redis.call('TTL', KEYS[2]) or 0
                    return math.max(pTtl, iTtl, 1)
                end
                local np = redis.call('INCR', KEYS[1])
                if np == 1 then redis.call('EXPIRE', KEYS[1], ttl) end
                local ni = redis.call('INCR', KEYS[2])
                if ni == 1 then redis.call('EXPIRE', KEYS[2], ttl) end
                return 0
                """, Long.class);
    }
}
