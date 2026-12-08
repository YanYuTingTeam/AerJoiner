-- KEYS: expiry set, owners hash, authoritative sample/hash (when accessible here).
-- ARGV: ticket, ttl ms, source, expected sample / allowed states, online, max, UUIDs...
if redis.replicate_commands then redis.replicate_commands() end
local online, capacity = tonumber(ARGV[5]), tonumber(ARGV[6])
if ARGV[3] == 'slp' then
    if redis.call('GET', KEYS[3]) ~= ARGV[4] then return 0 end
elseif ARGV[3] == 'game' then
    local room = redis.call('HMGET', KEYS[3], 'state', 'playerCount', 'maxPlayers')
    if not room[1] or not string.find(ARGV[4], '|' .. room[1] .. '|', 1, true) then return 0 end
    online, capacity = tonumber(room[2]), tonumber(room[3])
end
if not online or not capacity or online < 0 or capacity <= 0 then return 0 end
local clock = redis.call('TIME')
local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
for _, member in ipairs(redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', now)) do
    redis.call('HDEL', KEYS[2], member)
end
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
local needed = 0
for i = 7, #ARGV do
    local owner = redis.call('HGET', KEYS[2], ARGV[i])
    if owner and owner ~= ARGV[1] then return 0 end
    if not owner then needed = needed + 1 end
end
if needed > 0 and online + redis.call('ZCARD', KEYS[1]) + needed > capacity then return 0 end
local deadline = now + tonumber(ARGV[2])
for i = 7, #ARGV do
    redis.call('HSET', KEYS[2], ARGV[i], ARGV[1])
    redis.call('ZADD', KEYS[1], deadline, ARGV[i])
end
-- Individual scores own their lifetimes even if different lobbies have different TTLs.
local last = redis.call('ZREVRANGE', KEYS[1], 0, 0, 'WITHSCORES')
redis.call('PEXPIREAT', KEYS[1], last[2])
redis.call('PEXPIREAT', KEYS[2], last[2])
return 1
