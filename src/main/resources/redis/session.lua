-- Shared by inbound and outbound authorization, heartbeat, snapshot and movement.
-- Check again within each write because a new tab can take over after the inbound check.
local function ownsSession(meta, rid, uid, sid)
    return redis.call('HGET', meta, 'active') == 'true'
        and redis.call('HGET', meta .. ':sessions', uid) == sid
        and redis.call('SISMEMBER', meta .. ':members', uid) == 1
        and redis.call('GET', 'users:' .. uid .. ':rooms') == rid
        and (redis.call('HGET', meta, 'ttlSec') ~= '0'
            or (redis.call('HGET', meta, 'visibility') == '0'
                and redis.call('HEXISTS', meta .. ':pos', uid) == 1))
end
