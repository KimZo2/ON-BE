-- Shared by inbound and outbound authorization, heartbeat, snapshot and movement.
-- Check again within each write because a new tab can take over after the inbound check.
local function isGuestRoomMeta(meta)
    local kind = redis.call('HGET', meta, 'roomKind')
    if kind == 'PUBLIC_SCHOOL' or kind == 'FRIEND_SOLO' then return true end
    if kind then return false end
    return redis.call('HGET', meta, 'ttlSec') == '0' and redis.call('HGET', meta, 'visibility') == '0'
end

local function ownsSession(meta, rid, uid, sid)
    local ttlZero = redis.call('HGET', meta, 'ttlSec') == '0'
    local guestRoom = isGuestRoomMeta(meta)
    return redis.call('HGET', meta, 'active') == 'true'
        and redis.call('HGET', meta .. ':sessions', uid) == sid
        and redis.call('SISMEMBER', meta .. ':members', uid) == 1
        and redis.call('GET', 'users:' .. uid .. ':rooms') == rid
        and (not ttlZero or (guestRoom and redis.call('HEXISTS', meta .. ':pos', uid) == 1))
end
