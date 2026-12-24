-- 原子校验并调减投放缓存库存，避免并发扣成负数；若库存键缺失但存在未落库在途预扣（K6）则拒绝调减。
-- KEYS[1] offer:plan:{planId}:inventory:{inventoryId}
-- KEYS[2] offer:plan:{planId}:inventory:{inventoryId}:pending (可选)
-- ARGV[1] 调减数量 delta (> 0)
-- 返回：1=缓存不存在且无在途预扣，或调减成功；0=缓存库存不足或存在在途预扣冲突
local remaining = redis.call('GET', KEYS[1])
if not remaining then
    if KEYS[2] and redis.call('ZCARD', KEYS[2]) > 0 then
        return 0
    end
    return 1
end
local current = tonumber(remaining)
local delta = tonumber(ARGV[1])
if not current or current < delta then
    return 0
end
redis.call('DECRBY', KEYS[1], delta)
return 1
