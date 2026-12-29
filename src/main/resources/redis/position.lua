-- Shared by membership and movement. Upgrade the previous CSV on the first write.
local function readPosition(meta, uid)
    local raw = redis.call('HGET', meta .. ':pos', uid)
    if not raw then return nil end
    if string.sub(raw, 1, 1) == '{' then return cjson.decode(raw) end
    local name, x, y, seq, direction, avatar, moving =
        string.match(raw, '^(.*),([^,]+),([^,]+),[^,]+,(%d+),([^,]+),(%d+),([^,]+)$')
    if name then
        return {userId=uid, nickname=name, x=tonumber(x), y=tonumber(y), seq=tonumber(seq),
                direction=direction, avatar=tonumber(avatar), isMoving=moving == 'true', jumping=false, version=0}
    end
end

local function savePosition(meta, pos)
    pos.version = redis.call('HINCRBY', meta, 'version', 1)
    local raw = cjson.encode(pos)
    redis.call('HSET', meta .. ':pos', pos.userId, raw)
    return raw
end
