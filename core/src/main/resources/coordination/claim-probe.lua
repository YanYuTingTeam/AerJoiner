-- KEYS: sample, ownership lease, update window. ARGV: token, lease ms, window ms.
local sample = redis.call('GET', KEYS[1])
if redis.call('EXISTS', KEYS[3]) == 1 then return sample or 'busy' end
if redis.call('SET', KEYS[2], ARGV[1], 'PX', ARGV[2], 'NX') then
    -- Keep the window even if the owner disappears before publishing the first sample.
    redis.call('PSETEX', KEYS[3], ARGV[3], '1')
    return 'owner'
end
return sample or 'busy'
