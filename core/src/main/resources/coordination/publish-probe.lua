if redis.call('GET', KEYS[2]) ~= ARGV[1] then return 0 end
redis.call('PSETEX', KEYS[1], ARGV[4], ARGV[2])
redis.call('PSETEX', KEYS[3], ARGV[3], '1')
redis.call('DEL', KEYS[2])
return 1
