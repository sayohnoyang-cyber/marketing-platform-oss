if redis.replicate_commands then
    redis.replicate_commands()
end
-- 投放预扣前置（先扣 Redis、后落库）+ 幂等防篡改 + 同槽在途超时追踪 ZSet
-- KEYS[1] offer:plan:{planId}:inventory:{inventoryId}
-- KEYS[2] offer:plan:{planId}:inventory:{inventoryId}:quota:{userId}
-- KEYS[3] offer:plan:{planId}:quota:{userId}
-- KEYS[4] offer:plan:{planId}:inventory:{inventoryId}:ticket:{tid}
-- KEYS[5] offer:plan:{planId}:inventory:{inventoryId}:idem:{userId}:{reqIdHash}
-- KEYS[6] offer:plan:{planId}:inventory:{inventoryId}:pending
-- KEYS[7] offer:plan:{planId}:inventory:{inventoryId}:epoch
-- ARGV[1] 本场限领上限
-- ARGV[2] 方案总限领上限
-- ARGV[3] 过期秒数 ttlSeconds
-- ARGV[4] 缓存未初始化时的数据库兜底剩余（< 0 表示未回源）
-- ARGV[5] reqHash (CHAR(64))
-- ARGV[6] attrHash (活动与渠道指纹)
-- ARGV[7] issuerScope (如 merchant)
-- ARGV[8] 预生成票据 ID tid
-- ARGV[9] 预扣悬空租约毫秒数 leaseMs
-- ARGV[10] pending ZSet 成员 ({userId}|{tid}|{rawRequestId})
-- ARGV[11] 期望 epoch 版本号（仅 dbRemaining >= 0 回源时校验）
-- 返回 8 元组：{decision, planSeq, invSeq, tid, st, vid, reason, couponJson}
local d = redis.call('HMGET', KEYS[5], 'h', 'a', 'tid', 'st', 'ps', 'is', 'vid', 'reason', 'c')
if d[1] then
    if d[1] ~= ARGV[5] or (d[2] or '') ~= ARGV[6] then
        return {'conflict', 0, 0, d[3] or '', d[4] or '', '', '', ''}
    end
    -- H/R/S 按终态或进行态幂等分流；F（终态失败且已释放预扣）允许同参重开覆盖
    if d[4] ~= 'F' then
        return {'replay', tonumber(d[5] or '0'), tonumber(d[6] or '0'), d[3] or '', d[4] or '', d[7] or '', d[8] or '', d[9] or ''}
    end
end
local ttl = tonumber(ARGV[3]) or 0
local remaining = redis.call('GET', KEYS[1])
if not remaining then
    local dbRemaining = tonumber(ARGV[4])
    if not dbRemaining or dbRemaining < 0 then
        return {'needs_stock', 0, 0, '', '', '', '', ''}
    end
    local curEpoch = redis.call('GET', KEYS[7]) or '0'
    if curEpoch ~= ARGV[11] then
        -- 回源期间发生 adjust/freeze/invalidate，丢弃陈旧回源值并通知重新回源
        return {'needs_stock', 0, 0, '', '', '', '', ''}
    end
    if ttl > 0 then
        redis.call('SET', KEYS[1], dbRemaining, 'EX', ttl)
    else
        redis.call('SET', KEYS[1], dbRemaining)
    end
    remaining = dbRemaining
end
remaining = tonumber(remaining)
if remaining == nil or remaining <= 0 then
    return {'sold_out', 0, 0, '', '', '', '', ''}
end
local invLimit = tonumber(ARGV[1])
local planLimit = tonumber(ARGV[2])
local invClaimed = tonumber(redis.call('GET', KEYS[2]) or '0')
local planClaimed = tonumber(redis.call('GET', KEYS[3]) or '0')
if invClaimed >= invLimit or planClaimed >= planLimit then
    return {'quota_exceeded', planClaimed, invClaimed, '', '', '', '', ''}
end
local planNext = redis.call('INCR', KEYS[3])
local invNext = redis.call('INCR', KEYS[2])
if planNext == 1 and ttl > 0 then
    redis.call('EXPIRE', KEYS[3], ttl)
end
if invNext == 1 and ttl > 0 then
    redis.call('EXPIRE', KEYS[2], ttl)
end
redis.call('DECR', KEYS[1])
local marker = planNext .. ':' .. invNext
if ttl > 0 then
    redis.call('SET', KEYS[4], marker, 'EX', ttl)
else
    redis.call('SET', KEYS[4], marker)
end
redis.call('HSET', KEYS[5],
        'h', ARGV[5],
        'a', ARGV[6],
        'sc', ARGV[7],
        'tid', ARGV[8],
        'st', 'H',
        'ps', planNext,
        'is', invNext)
redis.call('HDEL', KEYS[5], 'vid', 'c', 'reason')
local idemTtl = ttl > 300 and ttl or 300
redis.call('EXPIRE', KEYS[5], idemTtl)
local t = redis.call('TIME')
local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local expireAtMs = nowMs + (tonumber(ARGV[9]) or 30000)
redis.call('ZADD', KEYS[6], expireAtMs, ARGV[10])
local pendingTtl = ttl > 3600 and ttl or 3600
redis.call('EXPIRE', KEYS[6], pendingTtl)
return {'reserved', planNext, invNext, ARGV[8], 'H', '', '', ''}
