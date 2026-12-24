-- 查单回源 DB 后条件回填 K5：仅当 K5 缺失，或同一 tid 且状态严格单调升级时允许写入，防止覆写 reopenFailed 的新预扣
-- KEYS[1] offer:plan:{planId}:inventory:{inventoryId}:idem:{userId}:{reqIdHash}
-- ARGV[1] tid
-- ARGV[2] targetSt ('R' | 'S' | 'F')
-- ARGV[3] reqHash
-- ARGV[4] attrHash
-- ARGV[5] issuerScope
-- ARGV[6] planSeq
-- ARGV[7] invSeq
-- ARGV[8] voucherId
-- ARGV[9] couponJson
-- ARGV[10] reason
-- ARGV[11] ttlSeconds
local function rank(st)
    if st == 'H' then return 1 end
    if st == 'R' then return 2 end
    if st == 'S' or st == 'F' then return 3 end
    return 0
end
local cur = redis.call('HMGET', KEYS[1], 'tid', 'st')
local targetRank = rank(ARGV[2])
if targetRank == 0 then
    return 0
end
if cur[1] then
    if cur[1] ~= ARGV[1] then
        return 0
    end
    if targetRank <= rank(cur[2]) then
        return 0
    end
end
redis.call('HSET', KEYS[1],
        'h', ARGV[3],
        'a', ARGV[4],
        'sc', ARGV[5],
        'tid', ARGV[1],
        'st', ARGV[2],
        'ps', ARGV[6],
        'is', ARGV[7])
if ARGV[2] == 'S' then
    redis.call('HSET', KEYS[1], 'vid', ARGV[8] or '', 'c', ARGV[9] or '')
    redis.call('HDEL', KEYS[1], 'reason')
elseif ARGV[2] == 'F' then
    redis.call('HSET', KEYS[1], 'reason', ARGV[10] or '')
    redis.call('HDEL', KEYS[1], 'vid', 'c')
else
    redis.call('HDEL', KEYS[1], 'vid', 'c', 'reason')
end
local ttl = tonumber(ARGV[11]) or 60
if ttl < 60 then
    ttl = 60
end
redis.call('EXPIRE', KEYS[1], ttl)
return 1
