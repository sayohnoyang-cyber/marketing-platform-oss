-- 仅当模板库存缓存键存在时原子扣减，避免模板划拨到活动投放后直领缓存未扣减引发双重超卖。
-- 若当前缓存值小于等于扣减量（例如存在在途直领预扣），安全钳位为 0 并保留原 TTL，
-- 既避免出现负库存，也避免直接 DEL 放行在途预扣对应的库存导致超卖。
-- KEYS[1] offer:plan:{planId}:inventory
-- ARGV[1] 扣减数量 delta (> 0)
-- 返回：1=键存在且已完成扣减/钳位，0=键不存在或扣减量非法
local delta = tonumber(ARGV[1])
if not delta or delta <= 0 then
    return 0
end
local remaining = redis.call('GET', KEYS[1])
if not remaining then
    return 0
end
local current = tonumber(remaining) or 0
if current <= delta then
    local pttl = redis.call('PTTL', KEYS[1])
    if pttl and pttl > 0 then
        redis.call('SET', KEYS[1], '0', 'PX', pttl)
    else
        redis.call('SET', KEYS[1], '0')
    end
    return 1
end
redis.call('DECRBY', KEYS[1], delta)
return 1
