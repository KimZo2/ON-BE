-- Standalone Redis. The previous room is read here so a failed switch cannot detach the caller.
local meta = KEYS[1]
local op, rid, uid, sid = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
local now, liveTtl = tonumber(ARGV[5]), tonumber(ARGV[6])
local result = {status='CLOSED_OR_NOT_FOUND', count=0}
local function currentRoom(user) return 'users:' .. user .. ':rooms' end
local function presence(room, user, owner) return 'presence:' .. room .. ':' .. user .. ':' .. owner end

local function release(room, user)
    local key = 'rooms:' .. room
    local owner = redis.call('HGET', key .. ':sessions', user)
    if owner then redis.call('DEL', presence(room, user, owner)) end
    redis.call('ZREM', key .. ':grace', user)
    redis.call('ZREM', key .. ':seen', user)
    redis.call('HDEL', key .. ':moveBudget', user, user .. ':jump')
    for _, suffix in ipairs({':pos', ':sessions', ':nicknames'}) do
        redis.call('HDEL', key .. suffix, user)
    end
    if redis.call('GET', currentRoom(user)) == room then redis.call('DEL', currentRoom(user)) end
    if redis.call('SREM', key .. ':members', user) == 1 and redis.call('EXISTS', key) == 1 then
        redis.call('HSET', key, 'roomCurrentPersonCnt', redis.call('SCARD', key .. ':members'))
        local version = redis.call('HINCRBY', key, 'version', 1)
        result.departures = result.departures or {}
        table.insert(result.departures, {roomId=room, userId=user, version=version})
    end
end

if op == 'LEAVE' or op == 'DISCONNECT' then
    if redis.call('HGET', meta .. ':sessions', uid) ~= sid then return cjson.encode(result) end
    if op == 'LEAVE' or tonumber(ARGV[7]) <= now or not ownsSession(meta, rid, uid, sid) then
        release(rid, uid)
    else
        -- A disconnected socket loses write access immediately. Its participant stays until the deadline.
        redis.call('HDEL', meta .. ':sessions', uid)
        redis.call('ZREM', meta .. ':seen', uid)
        redis.call('DEL', presence(rid, uid, sid))
        redis.call('ZADD', meta .. ':grace', math.min(now + 60000, tonumber(ARGV[7]) - 1), uid)
        local pos = readPosition(meta, uid)
        if pos and (pos.isMoving or pos.jumping) then
            pos.isMoving, pos.jumping = false, false
            savePosition(meta, pos)
            result.position = pos
        end
    end
    return cjson.encode(result)
end

if redis.call('HGET', meta, 'active') ~= 'true' then return cjson.encode(result) end

-- A missing live index must not leave phantom occupants or authorize a stale subscription.
-- In the normal case the cardinalities match, so no per-participant scan is required.
local members = meta .. ':members'
local size = redis.call('SCARD', members)
local active = redis.call('HLEN', meta .. ':sessions')
local school = redis.call('HGET', meta, 'ttlSec') == '0'
if size ~= active + redis.call('ZCARD', meta .. ':grace')
    or active ~= redis.call('ZCARD', meta .. ':seen')
    or size ~= tonumber(redis.call('HGET', meta, 'roomCurrentPersonCnt'))
    or (school and size ~= redis.call('HLEN', meta .. ':pos')) then
    for _, user in ipairs(redis.call('SMEMBERS', members)) do
        local live = redis.call('HEXISTS', meta .. ':sessions', user) == 1
            and redis.call('ZSCORE', meta .. ':seen', user)
        if (not live and not redis.call('ZSCORE', meta .. ':grace', user))
            or (school and redis.call('HEXISTS', meta .. ':pos', user) == 0) then
            release(rid, user)
        end
    end
    for _, suffix in ipairs({':sessions', ':pos'}) do
        for _, user in ipairs(redis.call('HKEYS', meta .. suffix)) do
            if redis.call('SISMEMBER', members, user) == 0 then release(rid, user) end
        end
    end
    redis.call('HSET', meta, 'roomCurrentPersonCnt', redis.call('SCARD', members))
end

-- A reconnect at the exact deadline wins. Never depend on the order of the timer and JOIN.
for _, user in ipairs(redis.call('ZRANGEBYSCORE', meta .. ':grace', '-inf', '(' .. now)) do
    release(rid, user)
end
for _, user in ipairs(redis.call('ZRANGEBYSCORE', meta .. ':seen', '-inf', now - liveTtl * 1000)) do
    release(rid, user)
end
if op == 'SWEEP' then
    if school then
        for _, user in ipairs(redis.call('SMEMBERS', members)) do
            if redis.call('GET', currentRoom(user)) ~= rid then release(rid, user) end
        end
    end
    return cjson.encode(result)
end

local guest = ARGV[8] == 'true'
if school ~= guest or (guest and redis.call('HGET', meta, 'visibility') ~= '0') then return cjson.encode(result) end
local already = redis.call('SISMEMBER', members, uid) == 1
local count = redis.call('SCARD', members)
local max = tonumber(redis.call('HGET', meta, 'roomMaximumPersonCnt') or '0')
if not already and count >= max then
    result.status, result.count = 'FULL', count
    return cjson.encode(result)
end

local previous = redis.call('GET', currentRoom(uid))
local hint = ARGV[12]
if not previous and hint ~= '' and redis.call('SISMEMBER', 'rooms:' .. hint .. ':members', uid) == 1 then
    previous = hint
end
previous = previous or rid
result.previousRoom = previous
local old = redis.call('HGET', 'rooms:' .. previous .. ':sessions', uid)
if old then
    result.previousSession = old
    redis.call('DEL', presence(previous, uid, old))
end
if previous ~= rid then release(previous, uid) end

redis.call('SADD', members, uid)
redis.call('ZREM', meta .. ':grace', uid)
redis.call('HSET', meta .. ':sessions', uid, sid)
redis.call('HSET', meta .. ':nicknames', uid, ARGV[9])
redis.call('ZADD', meta .. ':seen', now, uid)
redis.call('SET', presence(rid, uid, sid), '1', 'EX', liveTtl)
redis.call('SET', currentRoom(uid), rid, 'EX', ARGV[10])
redis.call('ZADD', 'rooms:hot', now, rid)
result.status = already and 'ALREADY' or 'OK'
result.count = redis.call('SCARD', members)
redis.call('HSET', meta, 'roomCurrentPersonCnt', result.count)

local pos = already and readPosition(meta, uid)
if not pos and guest then pos = {userId=uid, x=2200, y=536, direction='down', seq=0} end
if pos then
    pos.nickname, pos.avatar = ARGV[9], tonumber(ARGV[11])
    if old ~= sid then
        pos.isMoving, pos.jumping = false, false
        redis.call('HDEL', meta .. ':moveBudget', uid, uid .. ':jump')
    end
    savePosition(meta, pos)
    result.position = pos
end
return cjson.encode(result)
