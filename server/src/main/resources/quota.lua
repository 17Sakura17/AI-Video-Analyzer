-- ARGV: per-minute capacities. Optional final key gates one platform video for 30s.
local count = #ARGV
if #KEYS > count and redis.call('exists', KEYS[count + 1]) == 1 then return -1 end
local t = redis.call('time')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local balances = {}
-- One token costs 60000 units to avoid rounding fractional refills.
for i = 1, count do
    local cap = tonumber(ARGV[i])
    local prev = redis.call('hmget', KEYS[i], 'balance', 'time')
    local elapsed = math.max(0, now - (tonumber(prev[2]) or now))
    balances[i] = math.min(cap * 60000, (tonumber(prev[1]) or cap * 60000) + elapsed * cap)
    if balances[i] < 60000 then return 0 end
end
for i = 1, count do
    redis.call('hset', KEYS[i], 'balance', balances[i] - 60000, 'time', now)
    redis.call('expire', KEYS[i], 120)
end
if #KEYS > count then redis.call('set', KEYS[count + 1], '1', 'EX', 30) end
return 1
