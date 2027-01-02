-- Shared by membership and movement. Upgrade the previous CSV on the first write.
local COLLISION_DX = 36
local COLLISION_DY = 20
local COLLISION_EPS = 1e-9

local function readPosition(meta, uid)
    local raw = redis.call('HGET', meta .. ':pos', uid)
    if not raw then return nil end
    if string.sub(raw, 1, 1) == '{' then
        local pos = cjson.decode(raw)
        if pos.grace == nil then pos.grace = false end
        return pos
    end
    local name, x, y, seq, direction, avatar, moving =
        string.match(raw, '^(.*),([^,]+),([^,]+),[^,]+,(%d+),([^,]+),(%d+),([^,]+)$')
    if name then
        return {userId=uid, nickname=name, x=tonumber(x), y=tonumber(y), seq=tonumber(seq),
                direction=direction, avatar=tonumber(avatar), isMoving=moving == 'true', jumping=false, grace=false, version=0}
    end
end

local function savePosition(meta, pos)
    if pos.grace == nil then pos.grace = false end
    pos.version = redis.call('HINCRBY', meta, 'version', 1)
    local raw = cjson.encode(pos)
    redis.call('HSET', meta .. ':pos', pos.userId, raw)
    return raw
end

local function isBlockingParticipant(meta, uid, now, liveTtlMs)
    if redis.call('SISMEMBER', meta .. ':members', uid) == 0 then return false end
    if redis.call('SISMEMBER', meta .. ':seated', uid) == 1 then return false end
    if redis.call('ZSCORE', meta .. ':grace', uid) then return false end
    if redis.call('HEXISTS', meta .. ':sessions', uid) == 0 then return false end
    local seen = tonumber(redis.call('ZSCORE', meta .. ':seen', uid))
    if not seen then return false end
    if liveTtlMs and liveTtlMs > 0 and seen < now - liveTtlMs then return false end
    return true
end

local function ellipseDistSq(ax, ay, bx, by)
    local ux = (ax - bx) / COLLISION_DX
    local uy = (ay - by) / COLLISION_DY
    return ux * ux + uy * uy
end

local function collidesMove(ox, oy, nx, ny, px, py)
    local ux = (ox - px) / COLLISION_DX
    local uy = (oy - py) / COLLISION_DY
    local vx = (nx - px) / COLLISION_DX
    local vy = (ny - py) / COLLISION_DY
    local sx = vx - ux
    local sy = vy - uy
    local d0 = ux * ux + uy * uy
    local d1 = vx * vx + vy * vy
    local lenSq = sx * sx + sy * sy
    local minD = d0
    if lenSq > 0 then
        local t = -(ux * sx + uy * sy) / lenSq
        if t < 0 then t = 0 elseif t > 1 then t = 1 end
        local cx = ux + t * sx
        local cy = uy + t * sy
        minD = cx * cx + cy * cy
    end
    if d0 < 1 - COLLISION_EPS then
        -- Already overlapping: allow moving strictly farther away without tunneling closer through center.
        if d1 > d0 + COLLISION_EPS and minD >= d0 - 1e-6 then
            return false
        end
        return true
    end
    return minD < 1 - COLLISION_EPS
end
