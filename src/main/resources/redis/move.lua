local meta, uid, sid = KEYS[1], ARGV[1], ARGV[2]
if not ownsSession(meta, ARGV[13], uid, sid) then
    return {'NOT_MEMBER', 0}
end

local now, seq = tonumber(ARGV[3]), tonumber(ARGV[4])
local old = readPosition(meta, uid)
if old and seq <= old.seq then return {'STALE', old.seq} end

-- Walking refreshes at 10 Hz. Jump/landing edges get their own 5 Hz budget so a regular
-- walking frame can arrive at the same instant. Only the final transition to rest is free.
local moving, jumping = ARGV[8] == 'true', ARGV[9] == 'true'
local edge = (old and old.jumping or false) ~= jumping
local stopping = old and (old.isMoving or old.jumping) and not moving and not jumping
local budgetKey = meta .. ':moveBudget'
if not stopping then
    local field = edge and (uid .. ':jump') or uid
    local interval = edge and 200 or 100
    local nextTime = tonumber(redis.call('HGET', budgetKey, field)) or now
    if nextTime > now + 2 * interval then return {'RATE_LIMIT', old and old.seq or 0} end
    redis.call('HSET', budgetKey, field, math.max(nextTime, now) + interval)
end

local value = savePosition(meta, {userId=uid, nickname=ARGV[10], avatar=tonumber(ARGV[11]),
    x=tonumber(ARGV[5]), y=tonumber(ARGV[6]), direction=ARGV[7], seq=seq,
    isMoving=moving, jumping=jumping})
redis.call('ZADD', meta .. ':seen', now, uid)
redis.call('SET', KEYS[2], '1', 'EX', ARGV[12])
redis.call('SET', KEYS[3], ARGV[13], 'EX', ARGV[14])
redis.call('ZADD', KEYS[4], now, ARGV[13])
return {'OK', seq, value, edge and 1 or 0}
