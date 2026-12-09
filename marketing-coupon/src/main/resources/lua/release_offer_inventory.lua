-- KEYS[1] offer:plan:{planId}:inventory
-- KEYS[2] offer:plan:{planId}:quota:{userId}
-- KEYS[3] offer:plan:{planId}:ticket:{ticketId}
-- ARGV[1] 本次预扣序号，仅当票据匹配时回补库存
local ticket = redis.call('GET', KEYS[3])
local expected = ARGV[1]
if not ticket or tostring(ticket) ~= tostring(expected) then
    return 0
end
-- 票据精确匹配与后续 DEL 已保证回补幂等；只要已领计数大于 0 即执行 DECR，
-- 避免并发请求交错失败时因序号不等于当前最大值导致用户限领额度永久泄漏。
local claimed = tonumber(redis.call('GET', KEYS[2]) or '0')
if claimed and claimed > 0 then
    redis.call('DECR', KEYS[2])
end
redis.call('INCR', KEYS[1])
redis.call('DEL', KEYS[3])
return 1
