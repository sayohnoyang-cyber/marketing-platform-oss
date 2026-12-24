package com.sayohno.marketing.coupon.stock;

import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.redis.OfferInventoryKeys;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@ConditionalOnProperty(prefix = "marketing.redis", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RedisOfferStockGateway implements OfferStockGateway {
    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end return 0",
            Long.class
    );

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<List> acquireScript;
    private final DefaultRedisScript<Long> compensateScript;
    private final DefaultRedisScript<List> allocationAcquireScript;
    private final DefaultRedisScript<Long> allocationCompensateScript;
    private final DefaultRedisScript<Long> allocationDecreaseScript;
    private final DefaultRedisScript<Long> stockIncreaseScript;
    private final DefaultRedisScript<List> reserveHoldScript;
    private final DefaultRedisScript<Long> commitHoldScript;
    private final DefaultRedisScript<Long> releaseHoldScript;
    private final DefaultRedisScript<Long> finishHoldScript;
    private final DefaultRedisScript<Long> backfillClaimStatusScript;

    public RedisOfferStockGateway(StringRedisTemplate redis) {
        this.redis = redis;
        this.acquireScript = loadListScript("lua/reserve_offer_inventory.lua");
        this.compensateScript = loadLongScript("lua/release_offer_inventory.lua");
        this.allocationAcquireScript = loadListScript("lua/reserve_offer_quota.lua");
        this.allocationCompensateScript = loadLongScript("lua/release_offer_quota.lua");
        this.allocationDecreaseScript = loadLongScript("lua/trim_offer_quota.lua");
        this.stockIncreaseScript = loadLongScript("lua/increase_offer_stock.lua");
        this.reserveHoldScript = loadListScript("lua/reserve_offer_hold.lua");
        this.commitHoldScript = loadLongScript("lua/commit_offer_hold.lua");
        this.releaseHoldScript = loadLongScript("lua/release_offer_hold.lua");
        this.finishHoldScript = loadLongScript("lua/finish_offer_hold.lua");
        this.backfillClaimStatusScript = loadLongScript("lua/backfill_claim_status.lua");
    }

    private static DefaultRedisScript<List> loadListScript(String path) {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(List.class);
        return script;
    }

    private static DefaultRedisScript<Long> loadLongScript(String path) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(Long.class);
        return script;
    }

    @Override
    public StockDecision tryAcquire(long templateId, long userId, int limit, int dbStock, long ttlSeconds, long claimRequestId) {
        List<?> result = redis.execute(acquireScript,
                List.of(OfferInventoryKeys.planInventory(templateId),
                        OfferInventoryKeys.planQuota(userId, templateId),
                        OfferInventoryKeys.ticket(templateId, claimRequestId)),
                Integer.toString(limit), Long.toString(ttlSeconds), Integer.toString(dbStock));
        if (result == null || result.size() < 2) {
            throw new BizException(ErrorCode.SYSTEM, "库存脚本没有返回结果");
        }
        return new StockDecision(String.valueOf(result.get(0)), number(result.get(1)));
    }

    @Override
    public int compensate(long templateId, long userId, int claimSeq, long claimRequestId) {
        Long result = redis.execute(compensateScript,
                List.of(OfferInventoryKeys.planInventory(templateId),
                        OfferInventoryKeys.planQuota(userId, templateId),
                        OfferInventoryKeys.ticket(templateId, claimRequestId)),
                Integer.toString(claimSeq));
        if (result == null) {
            throw new BizException(ErrorCode.SYSTEM, "库存补偿脚本没有返回结果");
        }
        return result.intValue();
    }

    @Override
    public Integer readHold(long templateId, long claimRequestId) {
        String value = redis.opsForValue().get(OfferInventoryKeys.ticket(templateId, claimRequestId));
        return value == null ? null : Integer.valueOf(value);
    }

    @Override
    public void releaseHold(long templateId, long claimRequestId) {
        redis.delete(OfferInventoryKeys.ticket(templateId, claimRequestId));
    }

    @Override
    public void invalidatePlanStock(long templateId) {
        redis.delete(OfferInventoryKeys.planInventory(templateId));
    }

    @Override
    public StockDecision tryAcquireAllocation(long inventoryId, long templateId, long userId, int allocationLimit,
                                              int templateLimit, int dbRemaining, long ttlSeconds, long claimRequestId) {
        List<?> result = redis.execute(allocationAcquireScript, List.of(
                OfferInventoryKeys.inventory(templateId, inventoryId),
                OfferInventoryKeys.inventoryQuota(templateId, userId, inventoryId),
                OfferInventoryKeys.planQuota(userId, templateId),
                OfferInventoryKeys.inventoryTicket(templateId, inventoryId, claimRequestId)),
                Integer.toString(allocationLimit), Integer.toString(templateLimit),
                Long.toString(ttlSeconds), Integer.toString(dbRemaining));
        if (result == null || result.size() < 3) {
            throw new BizException(ErrorCode.SYSTEM, "投放库存脚本没有返回结果");
        }
        return new StockDecision(String.valueOf(result.get(0)), number(result.get(1)), number(result.get(2)));
    }

    @Override
    public int compensateAllocation(long inventoryId, long templateId, long userId, int templateCount, int allocCount, long claimRequestId) {
        Long result = redis.execute(allocationCompensateScript, List.of(
                OfferInventoryKeys.inventory(templateId, inventoryId),
                OfferInventoryKeys.inventoryQuota(templateId, userId, inventoryId),
                OfferInventoryKeys.planQuota(userId, templateId),
                OfferInventoryKeys.inventoryTicket(templateId, inventoryId, claimRequestId)),
                Integer.toString(templateCount), Integer.toString(allocCount));
        if (result == null) {
            throw new BizException(ErrorCode.SYSTEM, "投放补偿脚本没有返回结果");
        }
        return result.intValue();
    }

    @Override
    public HoldMark readAllocationHold(long templateId, long inventoryId, long claimRequestId) {
        String value = redis.opsForValue().get(OfferInventoryKeys.inventoryTicket(templateId, inventoryId, claimRequestId));
        return value == null ? null : HoldMark.parse(value);
    }

    @Override
    public void releaseAllocationHold(long templateId, long inventoryId, long claimRequestId) {
        redis.delete(OfferInventoryKeys.inventoryTicket(templateId, inventoryId, claimRequestId));
    }

    @Override
    public void increaseAllocationIfPresent(long templateId, long inventoryId, int delta) {
        if (delta <= 0) {
            return;
        }
        // 使用 Lua 在 Redis 单线程内原子校验存在并递增，防止键过期瞬间创建出无 TTL 的错账库存键。
        redis.execute(stockIncreaseScript, List.of(OfferInventoryKeys.inventory(templateId, inventoryId)), Integer.toString(delta));
    }

    @Override
    public void decreaseAllocationIfPresent(long templateId, long inventoryId, int delta) {
        if (delta <= 0) {
            return;
        }
        // 通过同槽 Lua 脚本校验并扣减库存，同时在库存键缺失但 K6 存在在途预扣时拒绝调减。
        Long result = redis.execute(allocationDecreaseScript,
                List.of(OfferInventoryKeys.inventory(templateId, inventoryId),
                        OfferInventoryKeys.inventoryPending(templateId, inventoryId)),
                Integer.toString(delta));
        if (result == null) {
            throw new BizException(ErrorCode.SYSTEM, "投放库存调减脚本没有返回结果");
        }
        if (result == 0L) {
            throw new BizException(ErrorCode.CONFLICT, "投放缓存库存不足或存在在途预扣，不能减少");
        }
    }

    @Override
    public void deleteAllocation(long templateId, long inventoryId) {
        redis.delete(OfferInventoryKeys.inventory(templateId, inventoryId));
        bumpAllocationEpoch(templateId, inventoryId);
    }

    @Override
    public Integer readAllocationRemaining(long templateId, long inventoryId) {
        String raw = redis.opsForValue().get(OfferInventoryKeys.inventory(templateId, inventoryId));
        return raw == null ? null : Math.max(0, Integer.parseInt(raw));
    }

    @Override
    public HoldReservation reserveAllocationHold(long inventoryId, long templateId, long userId, int allocationLimit,
                                                 int templateLimit, int dbRemaining, long ttlSeconds, String requestId,
                                                 String requestHash, String attrHash, String issuerScope,
                                                 long ticketId, long leaseMillis, String expectedEpoch) {
        String member = PendingHoldMember.encode(userId, ticketId, requestId);
        List<?> result = redis.execute(reserveHoldScript, List.of(
                        OfferInventoryKeys.inventory(templateId, inventoryId),
                        OfferInventoryKeys.inventoryQuota(templateId, userId, inventoryId),
                        OfferInventoryKeys.planQuota(userId, templateId),
                        OfferInventoryKeys.inventoryTicket(templateId, inventoryId, ticketId),
                        OfferInventoryKeys.inventoryIdem(templateId, inventoryId, userId, requestId),
                        OfferInventoryKeys.inventoryPending(templateId, inventoryId),
                        OfferInventoryKeys.inventoryEpoch(templateId, inventoryId)),
                Integer.toString(allocationLimit),
                Integer.toString(templateLimit),
                Long.toString(ttlSeconds),
                Integer.toString(dbRemaining),
                nonNull(requestHash),
                nonNull(attrHash),
                nonNull(issuerScope),
                Long.toString(ticketId),
                Long.toString(Math.max(1000L, leaseMillis)),
                member,
                expectedEpoch == null || expectedEpoch.isBlank() ? "0" : expectedEpoch);
        if (result == null || result.size() < 8) {
            throw new BizException(ErrorCode.SYSTEM, "投放预扣前置脚本没有返回完整结果");
        }
        return new HoldReservation(
                stringValue(result.get(0)),
                number(result.get(1)),
                number(result.get(2)),
                nullableLong(result.get(3)),
                stringValue(result.get(4)),
                nullableLong(result.get(5)),
                blankToNull(result.get(6)),
                blankToNull(result.get(7))
        );
    }

    @Override
    public int commitAllocationHold(long templateId, long inventoryId, long userId, String requestId, long ticketId, long ttlSeconds) {
        Long result = redis.execute(commitHoldScript, List.of(
                        OfferInventoryKeys.inventoryIdem(templateId, inventoryId, userId, requestId),
                        OfferInventoryKeys.inventoryPending(templateId, inventoryId)),
                Long.toString(ticketId),
                PendingHoldMember.encode(userId, ticketId, requestId),
                Long.toString(Math.max(300L, ttlSeconds)));
        return result == null ? 0 : result.intValue();
    }

    @Override
    public int releaseAllocationHold(long inventoryId, long templateId, long userId, String requestId, long ticketId,
                                     String failureReason, long failTtlSeconds, boolean markFailedInIdem) {
        Long result = redis.execute(releaseHoldScript, List.of(
                        OfferInventoryKeys.inventory(templateId, inventoryId),
                        OfferInventoryKeys.inventoryQuota(templateId, userId, inventoryId),
                        OfferInventoryKeys.planQuota(userId, templateId),
                        OfferInventoryKeys.inventoryTicket(templateId, inventoryId, ticketId),
                        OfferInventoryKeys.inventoryIdem(templateId, inventoryId, userId, requestId),
                        OfferInventoryKeys.inventoryPending(templateId, inventoryId)),
                Long.toString(ticketId),
                PendingHoldMember.encode(userId, ticketId, requestId),
                nonNull(failureReason),
                Long.toString(Math.max(60L, failTtlSeconds)),
                markFailedInIdem ? "1" : "0");
        if (result == null) {
            throw new BizException(ErrorCode.SYSTEM, "投放令牌回补脚本没有返回结果");
        }
        return result.intValue();
    }

    @Override
    public int finishAllocationHold(long templateId, long inventoryId, long userId, String requestId, long ticketId,
                                    long voucherId, String couponJson, String requestHash, String attrHash,
                                    String issuerScope, int planSeq, int invSeq, long ttlSeconds) {
        Long result = redis.execute(finishHoldScript, List.of(
                        OfferInventoryKeys.inventoryTicket(templateId, inventoryId, ticketId),
                        OfferInventoryKeys.inventoryIdem(templateId, inventoryId, userId, requestId),
                        OfferInventoryKeys.inventoryPending(templateId, inventoryId)),
                Long.toString(ticketId),
                PendingHoldMember.encode(userId, ticketId, requestId),
                Long.toString(voucherId),
                nonNull(couponJson),
                nonNull(requestHash),
                nonNull(attrHash),
                nonNull(issuerScope),
                Integer.toString(planSeq),
                Integer.toString(invSeq),
                Long.toString(Math.max(600L, ttlSeconds)));
        return result == null ? 0 : result.intValue();
    }

    @Override
    public int backfillClaimStatus(long templateId, long inventoryId, long userId, String requestId, long ticketId,
                                   String targetState, String requestHash, String attrHash, String issuerScope,
                                   int planSeq, int invSeq, Long voucherId, String couponJson,
                                   String failureReason, long ttlSeconds) {
        Long result = redis.execute(backfillClaimStatusScript,
                List.of(OfferInventoryKeys.inventoryIdem(templateId, inventoryId, userId, requestId)),
                Long.toString(ticketId),
                nonNull(targetState),
                nonNull(requestHash),
                nonNull(attrHash),
                nonNull(issuerScope),
                Integer.toString(planSeq),
                Integer.toString(invSeq),
                voucherId == null ? "" : Long.toString(voucherId),
                nonNull(couponJson),
                nonNull(failureReason),
                Long.toString(Math.max(60L, ttlSeconds)));
        return result == null ? 0 : result.intValue();
    }

    @Override
    public CachedClaimState readIdemState(long templateId, long inventoryId, long userId, String requestId) {
        Map<Object, Object> entries = redis.opsForHash().entries(
                OfferInventoryKeys.inventoryIdem(templateId, inventoryId, userId, requestId));
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        String requestHash = blankToNull(entries.get("h"));
        String state = blankToNull(entries.get("st"));
        if (requestHash == null || state == null) {
            return null;
        }
        return new CachedClaimState(
                requestHash,
                stringValue(entries.get("a")),
                blankToNull(entries.get("sc")),
                nullableLong(entries.get("tid")),
                state,
                entries.get("ps") == null ? 0 : number(entries.get("ps")),
                entries.get("is") == null ? 0 : number(entries.get("is")),
                nullableLong(entries.get("vid")),
                blankToNull(entries.get("reason")),
                blankToNull(entries.get("c"))
        );
    }

    @Override
    public boolean isClaimMissCached(long templateId, long inventoryId, long userId, String requestId) {
        return Boolean.TRUE.equals(redis.hasKey(OfferInventoryKeys.inventoryMiss(templateId, inventoryId, userId, requestId)));
    }

    @Override
    public void markClaimMissCached(long templateId, long inventoryId, long userId, String requestId, long ttlSeconds) {
        long safeTtl = Math.max(1L, ttlSeconds);
        redis.opsForValue().set(OfferInventoryKeys.inventoryMiss(templateId, inventoryId, userId, requestId), "1",
                Duration.ofSeconds(safeTtl));
    }

    @Override
    public long countPendingHolds(long templateId, long inventoryId) {
        Long count = redis.opsForZSet().zCard(OfferInventoryKeys.inventoryPending(templateId, inventoryId));
        return count == null ? 0L : count;
    }

    @Override
    public List<PendingHoldMember> scanExpiredPendingHolds(long templateId, long inventoryId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        long nowMs = redisTimeMillis();
        Set<String> rawMembers = redis.opsForZSet().rangeByScore(
                OfferInventoryKeys.inventoryPending(templateId, inventoryId),
                Double.NEGATIVE_INFINITY,
                nowMs,
                0,
                limit);
        if (rawMembers == null || rawMembers.isEmpty()) {
            return List.of();
        }
        List<PendingHoldMember> result = new ArrayList<>(rawMembers.size());
        for (String raw : rawMembers) {
            try {
                result.add(PendingHoldMember.parse(raw));
            } catch (IllegalArgumentException ignored) {
                redis.opsForZSet().remove(OfferInventoryKeys.inventoryPending(templateId, inventoryId), raw);
            }
        }
        return result;
    }

    @Override
    public void removePendingHold(long templateId, long inventoryId, PendingHoldMember member) {
        if (member == null) {
            return;
        }
        redis.opsForZSet().remove(OfferInventoryKeys.inventoryPending(templateId, inventoryId), member.encode());
    }

    @Override
    public String readAllocationEpoch(long templateId, long inventoryId) {
        String raw = redis.opsForValue().get(OfferInventoryKeys.inventoryEpoch(templateId, inventoryId));
        return raw == null || raw.isBlank() ? "0" : raw;
    }

    @Override
    public long bumpAllocationEpoch(long templateId, long inventoryId) {
        Long next = redis.opsForValue().increment(OfferInventoryKeys.inventoryEpoch(templateId, inventoryId));
        return next == null ? 0L : next;
    }

    @Override
    public boolean tryAcquireRebuildLock(long templateId, long inventoryId, String ownerToken, long leaseMillis) {
        Boolean acquired = redis.opsForValue().setIfAbsent(
                OfferInventoryKeys.inventoryRebuildLock(templateId, inventoryId),
                ownerToken,
                Duration.ofMillis(Math.max(500L, leaseMillis)));
        return Boolean.TRUE.equals(acquired);
    }

    @Override
    public void releaseRebuildLock(long templateId, long inventoryId, String ownerToken) {
        redis.execute(RELEASE_LOCK_SCRIPT,
                List.of(OfferInventoryKeys.inventoryRebuildLock(templateId, inventoryId)),
                ownerToken);
    }

    private long redisTimeMillis() {
        try {
            Long time = redis.execute((RedisCallback<Long>) RedisConnection::time);
            if (time != null && time > 0) {
                return time;
            }
        } catch (RuntimeException ignored) {
        }
        return System.currentTimeMillis();
    }

    private static int number(Object value) {
        if (value == null) {
            return 0;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? 0 : Integer.parseInt(text);
    }

    private static Long nullableLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : Long.parseLong(text);
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String blankToNull(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
