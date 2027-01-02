-- Standalone Redis. The previous room is read here so a failed switch cannot detach the caller.
local meta = KEYS[1]
local op, rid, uid, sid = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
local now, liveTtl = tonumber(ARGV[5]), tonumber(ARGV[6])
local result = {status='CLOSED_OR_NOT_FOUND', count=0}
local function currentRoom(user) return 'users:' .. user .. ':rooms' end
local function presence(room, user, owner) return 'presence:' .. room .. ':' .. user .. ':' .. owner end
local function joinAttemptKey(user) return 'users:' .. user .. ':joinAttempt' end
local function joinAbortedKey(attempt) return 'join:aborted:' .. attempt end
local function joinUndoKey(attempt) return 'join:undo:' .. attempt end
local attemptTtl = math.max(liveTtl or 120, tonumber(ARGV[10]) or 360)

local function release(room, user)
    local key = 'rooms:' .. room
    local owner = redis.call('HGET', key .. ':sessions', user)
    if owner then redis.call('DEL', presence(room, user, owner)) end
    redis.call('ZREM', key .. ':grace', user)
    redis.call('ZREM', key .. ':seen', user)
    redis.call('SREM', key .. ':seated', user)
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

local attemptId = ARGV[15] or ''
if op == 'JOIN' then
    if attemptId ~= '' and redis.call('EXISTS', joinAbortedKey(attemptId)) == 1 then
        result.status = 'ERROR'
        return cjson.encode(result)
    end
    local deadline = tonumber(ARGV[14] or '0')
    if deadline and deadline > 0 then
        local t = redis.call('TIME')
        local redisNow = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
        if redisNow > deadline then
            result.status = 'ERROR'
            return cjson.encode(result)
        end
    end
end

if op == 'ABORT' then
    if attemptId == '' then
        result.status = 'OK'
        return cjson.encode(result)
    end
    redis.call('SET', joinAbortedKey(attemptId), '1', 'EX', attemptTtl)
    if redis.call('GET', joinAttemptKey(uid)) ~= attemptId then
        redis.call('DEL', joinUndoKey(attemptId))
        result.status = 'OK'
        return cjson.encode(result)
    end
    redis.call('DEL', joinAttemptKey(uid))
    local undoRaw = redis.call('GET', joinUndoKey(attemptId))
    redis.call('DEL', joinUndoKey(attemptId))
    local undo = undoRaw and cjson.decode(undoRaw) or nil
    local prevRoom = undo and undo.roomId or nil
    local roomTtl = tonumber(ARGV[10]) or 360
    if prevRoom ~= rid then
        release(rid, uid)
    else
        local curSession = redis.call('HGET', meta .. ':sessions', uid)
        if curSession then
            redis.call('DEL', presence(rid, uid, curSession))
        end
    end
    if undo and prevRoom then
        local prevMeta = 'rooms:' .. prevRoom
        if redis.call('HGET', prevMeta, 'active') == 'true' then
            local prevMembers = prevMeta .. ':members'
            local prevMax = tonumber(redis.call('HGET', prevMeta, 'roomMaximumPersonCnt') or '0')
            local prevAlready = redis.call('SISMEMBER', prevMembers, uid) == 1
            if prevMax > 0 and not prevAlready and redis.call('SCARD', prevMembers) >= prevMax then
                result.status = 'FULL'
                result.count = redis.call('SCARD', prevMembers)
                return cjson.encode(result)
            end
            redis.call('SADD', prevMembers, uid)
            if undo.session and undo.session ~= '' then
                redis.call('HSET', prevMeta .. ':sessions', uid, undo.session)
                redis.call('ZREM', prevMeta .. ':grace', uid)
                redis.call('ZADD', prevMeta .. ':seen', now, uid)
                redis.call('SET', presence(prevRoom, uid, undo.session), '1', 'EX', liveTtl)
            elseif undo.grace then
                redis.call('HDEL', prevMeta .. ':sessions', uid)
                redis.call('ZREM', prevMeta .. ':seen', uid)
                redis.call('ZADD', prevMeta .. ':grace', tonumber(undo.grace), uid)
            end
            if undo.nickname then
                redis.call('HSET', prevMeta .. ':nicknames', uid, undo.nickname)
            end
            if undo.pos then
                redis.call('HSET', prevMeta .. ':pos', uid, undo.pos)
            end
            if undo.seated then
                redis.call('SADD', prevMeta .. ':seated', uid)
            else
                redis.call('SREM', prevMeta .. ':seated', uid)
            end
            redis.call('SET', currentRoom(uid), prevRoom, 'EX', roomTtl)
            redis.call('HSET', prevMeta, 'roomCurrentPersonCnt', redis.call('SCARD', prevMembers))
            redis.call('ZADD', 'rooms:hot', now, prevRoom)
            result.previousRoom = prevRoom
        elseif prevRoom == rid then
            release(rid, uid)
        end
    end
    result.status = 'OK'
    return cjson.encode(result)
end

if op == 'LEAVE' or op == 'DISCONNECT' then
    if redis.call('HGET', meta .. ':sessions', uid) ~= sid then return cjson.encode(result) end
    redis.call('DEL', joinAttemptKey(uid))
    if op == 'LEAVE' or tonumber(ARGV[7]) <= now or not ownsSession(meta, rid, uid, sid) then
        release(rid, uid)
    else
        -- A disconnected socket loses write access immediately. Its participant stays until the deadline.
        redis.call('HDEL', meta .. ':sessions', uid)
        redis.call('ZREM', meta .. ':seen', uid)
        redis.call('DEL', presence(rid, uid, sid))
        redis.call('ZADD', meta .. ':grace', math.min(now + 60000, tonumber(ARGV[7]) - 1), uid)
        local pos = readPosition(meta, uid)
        if pos then
            pos.isMoving, pos.jumping, pos.grace = false, false, true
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
local guestRoom = isGuestRoomMeta(meta)
if size ~= active + redis.call('ZCARD', meta .. ':grace')
    or active ~= redis.call('ZCARD', meta .. ':seen')
    or size ~= tonumber(redis.call('HGET', meta, 'roomCurrentPersonCnt'))
    or (guestRoom and size ~= redis.call('HLEN', meta .. ':pos')) then
    for _, user in ipairs(redis.call('SMEMBERS', members)) do
        local live = redis.call('HEXISTS', meta .. ':sessions', user) == 1
            and redis.call('ZSCORE', meta .. ':seen', user)
        if (not live and not redis.call('ZSCORE', meta .. ':grace', user))
            or (guestRoom and redis.call('HEXISTS', meta .. ':pos', user) == 0) then
            release(rid, user)
        end
    end
    for _, suffix in ipairs({':sessions', ':pos'}) do
        for _, user in ipairs(redis.call('HKEYS', meta .. suffix)) do
            if redis.call('SISMEMBER', members, user) == 0 then release(rid, user) end
        end
    end
    for _, user in ipairs(redis.call('SMEMBERS', meta .. ':seated')) do
        if redis.call('SISMEMBER', members, user) == 0 then redis.call('SREM', meta .. ':seated', user) end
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
    if guestRoom then
        for _, user in ipairs(redis.call('SMEMBERS', members)) do
            if redis.call('GET', currentRoom(user)) ~= rid then release(rid, user) end
        end
    end
    for _, user in ipairs(redis.call('SMEMBERS', meta .. ':seated')) do
        if redis.call('SISMEMBER', members, user) == 0 then redis.call('SREM', meta .. ':seated', user) end
    end
    return cjson.encode(result)
end

local guest = ARGV[8] == 'true'
if guestRoom ~= guest then return cjson.encode(result) end
local already = redis.call('SISMEMBER', members, uid) == 1
local returningOnly = ARGV[13] == 'true'
if returningOnly and (not already or redis.call('GET', currentRoom(uid)) ~= rid) then
    result.status, result.count = 'INVALID_INVITE', redis.call('SCARD', members)
    return cjson.encode(result)
end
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
if attemptId ~= '' then
    local prevMeta = 'rooms:' .. previous
    if redis.call('SISMEMBER', prevMeta .. ':members', uid) == 1 then
        local prevSession = redis.call('HGET', prevMeta .. ':sessions', uid)
        local prevGrace = redis.call('ZSCORE', prevMeta .. ':grace', uid)
        local prevNickname = redis.call('HGET', prevMeta .. ':nicknames', uid)
        local prevPos = redis.call('HGET', prevMeta .. ':pos', uid)
        local prevSeated = redis.call('SISMEMBER', prevMeta .. ':seated', uid) == 1
        local undo = {
            roomId = previous,
            session = prevSession or nil,
            grace = prevGrace or nil,
            nickname = prevNickname or nil,
            pos = prevPos or nil,
            seated = prevSeated
        }
        redis.call('SET', joinUndoKey(attemptId), cjson.encode(undo), 'EX', attemptTtl)
    end
end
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
if attemptId ~= '' then
    redis.call('SET', joinAttemptKey(uid), attemptId, 'EX', attemptTtl)
else
    redis.call('DEL', joinAttemptKey(uid))
end
result.status = already and 'ALREADY' or 'OK'
result.count = redis.call('SCARD', members)
redis.call('HSET', meta, 'roomCurrentPersonCnt', result.count)

if not already then
    redis.call('SREM', meta .. ':seated', uid)
end
local pos = already and readPosition(meta, uid)
if not pos and guest then
    local sx = tonumber(redis.call('HGET', meta, 'spawnX')) or 2200
    local sy = tonumber(redis.call('HGET', meta, 'spawnY')) or 536
    local sdir = redis.call('HGET', meta, 'spawnDir') or 'down'
    local liveTtlMs = (liveTtl or 120) * 1000
    local blockers = {}
    for _, otherUid in ipairs(redis.call('SMEMBERS', members)) do
        if otherUid ~= uid and isBlockingParticipant(meta, otherUid, now, liveTtlMs) then
            local otherPos = readPosition(meta, otherUid)
            if otherPos and otherPos.x and otherPos.y then
                table.insert(blockers, {otherPos.x, otherPos.y})
            end
        end
    end
    local spawnOffsets = {
        {0, 0}, {40, 0}, {-40, 0}, {0, 24}, {0, -24},
        {40, 24}, {-40, 24}, {40, -24}, {-40, -24},
        {0, 48}, {0, -48}, {40, 48}, {-40, 48}
    }
    local chosenX, chosenY = sx, sy
    for _, offset in ipairs(spawnOffsets) do
        local cx, cy = sx + offset[1], sy + offset[2]
        local free = true
        for _, blocker in ipairs(blockers) do
            if ellipseDistSq(cx, cy, blocker[1], blocker[2]) < 1 - COLLISION_EPS then
                free = false
                break
            end
        end
        if free then
            chosenX, chosenY = cx, cy
            break
        end
    end
    pos = {userId=uid, x=chosenX, y=chosenY, direction=sdir, seq=0, grace=false}
end
if pos then
    pos.nickname, pos.avatar, pos.grace = ARGV[9], tonumber(ARGV[11]), false
    if old ~= sid then
        pos.isMoving, pos.jumping = false, false
        redis.call('HDEL', meta .. ':moveBudget', uid, uid .. ':jump')
    end
    savePosition(meta, pos)
    result.position = pos
end
return cjson.encode(result)
