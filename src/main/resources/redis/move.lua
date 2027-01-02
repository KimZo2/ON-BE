local meta, uid, sid = KEYS[1], ARGV[1], ARGV[2]
if not ownsSession(meta, ARGV[13], uid, sid) then
    return {'NOT_MEMBER', 0}
end

local now, seq = tonumber(ARGV[3]), tonumber(ARGV[4])
local old = readPosition(meta, uid)
if old and seq <= old.seq then return {'STALE', old.seq} end

-- Walking refreshes at 10 Hz. Jump/landing edges get their own 5 Hz budget so a regular
-- walking frame can arrive at the same instant. Only the final transition to rest is free.
local nx, ny = tonumber(ARGV[5]), tonumber(ARGV[6])
local moving, jumping = ARGV[8] == 'true', ARGV[9] == 'true'
local edge = (old and old.jumping or false) ~= jumping
local stopping = old and (old.isMoving or old.jumping) and not moving and not jumping
local budgetKey = meta .. ':moveBudget'
local budgetField, budgetInterval, nextTime = nil, nil, nil
if not stopping then
    budgetField = edge and (uid .. ':jump') or uid
    budgetInterval = edge and 200 or 100
    nextTime = tonumber(redis.call('HGET', budgetKey, budgetField)) or now
    if nextTime > now + 2 * budgetInterval then return {'RATE_LIMIT', old and old.seq or 0} end
end

local liveTtl = tonumber(ARGV[12]) or 120
local liveTtlMs = liveTtl * 1000
if isGuestRoomMeta(meta) then
    -- A participant permitted to move is not seated; clear any stale seated flag atomically.
    redis.call('SREM', meta .. ':seated', uid)
    local ox = old and old.x or nx
    local oy = old and old.y or ny
    local moved = math.abs(nx - ox) > COLLISION_EPS or math.abs(ny - oy) > COLLISION_EPS
    if moved then
        for _, otherUid in ipairs(redis.call('SMEMBERS', meta .. ':members')) do
            if otherUid ~= uid and isBlockingParticipant(meta, otherUid, now, liveTtlMs) then
                local otherPos = readPosition(meta, otherUid)
                if otherPos and otherPos.x and otherPos.y and collidesMove(ox, oy, nx, ny, otherPos.x, otherPos.y) then
                    -- Do not consume moveBudget on COLLISION; keep session presence alive.
                    redis.call('ZADD', meta .. ':seen', now, uid)
                    redis.call('SET', KEYS[2], '1', 'EX', ARGV[12])
                    redis.call('SET', KEYS[3], ARGV[13], 'EX', ARGV[14])
                    redis.call('ZADD', KEYS[4], now, ARGV[13])
                    return {'COLLISION', old and old.seq or 0, old and cjson.encode(old) or ''}
                end
            end
        end
    end
end

if not stopping then
    redis.call('HSET', budgetKey, budgetField, math.max(nextTime, now) + budgetInterval)
end

local value = savePosition(meta, {userId=uid, nickname=ARGV[10], avatar=tonumber(ARGV[11]),
    x=nx, y=ny, direction=ARGV[7], seq=seq,
    isMoving=moving, jumping=jumping, grace=false})
redis.call('ZADD', meta .. ':seen', now, uid)
redis.call('SET', KEYS[2], '1', 'EX', ARGV[12])
redis.call('SET', KEYS[3], ARGV[13], 'EX', ARGV[14])
redis.call('ZADD', KEYS[4], now, ARGV[13])
return {'OK', seq, value, edge and 1 or 0}
