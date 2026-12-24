-- KEYS: buckets, optional refresh fence, optional import receipt.
-- ARGV: bucket count, refresh flag, receipt owner (empty for non-import), capacity/refill pairs.
local n = tonumber(ARGV[1])
local fence = ARGV[2] == '1'
local owner = ARGV[3]
if owner ~= '' and redis.call('exists', KEYS[#KEYS]) == 1 then return 1 end
if fence and redis.call('exists', KEYS[n+1]) == 1 then return -1 end
local t = redis.call('time')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local balances, ttls = {}, {}
local ttl = 120
-- One token costs 60000 units. Check every dimension before changing any balance.
for i = 1,n do
    local cap, refill = tonumber(ARGV[2*i+2]), tonumber(ARGV[2*i+3])
    local prev = redis.call('hmget', KEYS[i], 'balance', 'time')
    local elapsed = math.max(0, now - (tonumber(prev[2]) or now))
    balances[i] = math.min(cap * 60000, (tonumber(prev[1]) or cap * 60000) + elapsed * refill)
    if balances[i] < 60000 then return -1-i end
    ttls[i] = math.max(120, math.ceil(60 * cap / refill) + 1)
    ttl = math.max(ttl, ttls[i])
end
for i = 1,n do
    redis.call('hset', KEYS[i], 'balance', balances[i] - 60000, 'time', now)
    redis.call('expire', KEYS[i], ttls[i])
end
if fence then redis.call('set', KEYS[n+1], owner ~= '' and owner or '1', 'EX', 30) end
if owner ~= '' then redis.call('set', KEYS[#KEYS], owner, 'EX', ttl) end
return 1
