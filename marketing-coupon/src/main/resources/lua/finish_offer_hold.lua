-- 异步/同步 commit() 成功落库发券后：原子清理 K4/K6 并将 K5 推进至终态 S（携带 voucherId 与券 JSON）
-- KEYS[1] offer:plan:{planId}:inventory:{inventoryId}:ticket:{tid}
-- KEYS[2] offer:plan:{planId}:inventory:{inventoryId}:idem:{userId}:{reqIdHash}
-- KEYS[3] offer:plan:{planId}:inventory:{inventoryId}:pending
-- ARGV[1] tid
-- ARGV[2] pending ZSet 成员 ({userId}|{tid}|{rawRequestId})
-- ARGV[3] voucherId
-- ARGV[4] couponJson
-- ARGV[5] reqHash
-- ARGV[6] attrHash
-- ARGV[7] issuerScope
-- ARGV[8] planSeq
-- ARGV[9] invSeq
-- ARGV[10] K5 成功态 TTL 秒数（保底 600s）
redis.call('DEL', KEYS[1])
redis.call('ZREM', KEYS[3], ARGV[2])
local existingTid = redis.call('HGET', KEYS[2], 'tid')
if not existingTid or existingTid == ARGV[1] then
    redis.call('HSET', KEYS[2],
            'h', ARGV[5],
            'a', ARGV[6],
            'sc', ARGV[7],
            'tid', ARGV[1],
            'st', 'S',
            'ps', ARGV[8],
            'is', ARGV[9],
            'vid', ARGV[3],
            'c', ARGV[4] or '')
    redis.call('HDEL', KEYS[2], 'reason')
    local ttl = tonumber(ARGV[10]) or 600
    if ttl < 600 then
        ttl = 600
    end
    redis.call('EXPIRE', KEYS[2], ttl)
    return 1
end
return 0
