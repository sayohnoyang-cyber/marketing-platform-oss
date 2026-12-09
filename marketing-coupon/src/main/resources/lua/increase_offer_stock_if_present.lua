-- 仅当库存缓存键存在时原子执行 INCRBY，消除 hasKey + increment 非原子竞态
-- （防止键在两次命令之间过期后被重建为无 TTL 且仅含 delta 的错误库存）。
-- KEYS[1] 模板库存键或投放库存键
-- ARGV[1] 增加数量 delta (> 0)
-- 返回：1=键存在且已原子增加，0=键不存在或增量非法（安全跳过）
local delta = tonumber(ARGV[1])
if not delta or delta <= 0 then
    return 0
end
if redis.call('EXISTS', KEYS[1]) == 1 then
    redis.call('INCRBY', KEYS[1], delta)
    return 1
end
return 0
