-- 短事务成功落库 claim_ticket(RESERVED) 后：推进 K5 (H -> R) 并移出 pending ZSet
-- KEYS[1] offer:plan:{planId}:inventory:{inventoryId}:idem:{userId}:{reqIdHash}
-- KEYS[2] offer:plan:{planId}:inventory:{inventoryId}:pending
-- ARGV[1] tid
-- ARGV[2] pending ZSet 成员 ({userId}|{tid}|{rawRequestId})
-- ARGV[3] K5 TTL 秒数（保底 300s）
redis.call('ZREM', KEYS[2], ARGV[2])
local cur = redis.call('HMGET', KEYS[1], 'tid', 'st')
if cur[1] == ARGV[1] and cur[2] == 'H' then
    redis.call('HSET', KEYS[1], 'st', 'R')
    local ttl = tonumber(ARGV[3]) or 300
    if ttl < 300 then
        ttl = 300
    end
    redis.call('EXPIRE', KEYS[1], ttl)
    return 1
end
return 0
