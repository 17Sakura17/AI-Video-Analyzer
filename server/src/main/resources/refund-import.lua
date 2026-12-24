-- Return only credits owned by this submission. Never clear a newer video's refresh fence.
local owner = ARGV[1]
if redis.call('get', KEYS[1]) ~= owner then return 0 end
local n = #ARGV - 1
for i=1,n do
    local balance = redis.call('hget', KEYS[i+1], 'balance')
    if balance then
        redis.call('hset', KEYS[i+1], 'balance', math.min(tonumber(ARGV[i+1])*60000, tonumber(balance)+60000))
    end
end
if #KEYS > n+1 and redis.call('get', KEYS[#KEYS]) == owner then redis.call('del', KEYS[#KEYS]) end
return redis.call('del', KEYS[1])
