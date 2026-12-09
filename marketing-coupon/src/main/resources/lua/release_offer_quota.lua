-- KEYS[1] offer:plan:{planId}:inventory:{inventoryId}
-- KEYS[2] offer:plan:{planId}:inventory:{inventoryId}:quota:{userId}
-- KEYS[3] offer:plan:{planId}:quota:{userId}
-- KEYS[4] offer:plan:{planId}:ticket:inv:{inventoryId}:{claimKey}
-- ARGV[1] 方案序号
-- ARGV[2] 本场序号
local ticket = redis.call('GET', KEYS[4])
local expected = ARGV[1] .. ':' .. ARGV[2]
if not ticket or tostring(ticket) ~= tostring(expected) then
    return 0
end
-- 票据匹配与后续 DEL 已保障本次回补幂等；只要当前已领计数大于 0 即执行 DECR，
-- 防止并发领券中先序请求失败时因计数已被后续请求递增而造成限领额度永久泄漏。
local planClaimed = tonumber(redis.call('GET', KEYS[3]) or '0')
if planClaimed and planClaimed > 0 then
    redis.call('DECR', KEYS[3])
end
local invClaimed = tonumber(redis.call('GET', KEYS[2]) or '0')
if invClaimed and invClaimed > 0 then
    redis.call('DECR', KEYS[2])
end
redis.call('INCR', KEYS[1])
redis.call('DEL', KEYS[4])
return 1
