-- 基于 tid 令牌隔离的预扣回补脚本（供 DB 回滚、Sweeper 判死、异步终态失败复用）
-- KEYS[1] offer:plan:{planId}:inventory:{inventoryId}
-- KEYS[2] offer:plan:{planId}:inventory:{inventoryId}:quota:{userId}
-- KEYS[3] offer:plan:{planId}:quota:{userId}
-- KEYS[4] offer:plan:{planId}:inventory:{inventoryId}:ticket:{tid}
-- KEYS[5] offer:plan:{planId}:inventory:{inventoryId}:idem:{userId}:{reqIdHash}
-- KEYS[6] offer:plan:{planId}:inventory:{inventoryId}:pending
-- ARGV[1] tid
-- ARGV[2] pending ZSet 成员 ({userId}|{tid}|{rawRequestId})
-- ARGV[3] failureReason（markFailedInIdem=1 时写入）
-- ARGV[4] K5 失败态 TTL 秒数（默认 300）
-- ARGV[5] markFailedInIdem（'1'=标记 K5.st='F' 供查单返回失败原因；'0'=删除 K5）
redis.call('ZREM', KEYS[6], ARGV[2])
local ticket = redis.call('GET', KEYS[4])
if not ticket then
    return 0
end
local cur = redis.call('HMGET', KEYS[5], 'tid', 'st')
-- 若该 tid 已完成落库发券（st=='S'），严禁回补库存，仅清理残留 K4
if cur[1] == ARGV[1] and cur[2] == 'S' then
    redis.call('DEL', KEYS[4])
    return 0
end
local planClaimed = tonumber(redis.call('GET', KEYS[3]) or '0')
if planClaimed > 0 then
    redis.call('DECR', KEYS[3])
end
local invClaimed = tonumber(redis.call('GET', KEYS[2]) or '0')
if invClaimed > 0 then
    redis.call('DECR', KEYS[2])
end
if redis.call('EXISTS', KEYS[1]) == 1 then
    redis.call('INCR', KEYS[1])
end
redis.call('DEL', KEYS[4])
if cur[1] == ARGV[1] then
    if ARGV[5] == '1' then
        redis.call('HSET', KEYS[5], 'st', 'F', 'reason', ARGV[3] or '')
        redis.call('HDEL', KEYS[5], 'vid', 'c')
        local failTtl = tonumber(ARGV[4]) or 300
        if failTtl < 60 then
            failTtl = 60
        end
        redis.call('EXPIRE', KEYS[5], failTtl)
    else
        redis.call('DEL', KEYS[5])
    end
end
return 1
