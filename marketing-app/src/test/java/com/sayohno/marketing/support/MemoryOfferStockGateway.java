package com.sayohno.marketing.support;

import com.sayohno.marketing.common.exception.BizException;
import com.sayohno.marketing.common.hash.RequestHashes;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.coupon.stock.CachedClaimState;
import com.sayohno.marketing.coupon.stock.HoldMark;
import com.sayohno.marketing.coupon.stock.HoldReservation;
import com.sayohno.marketing.coupon.stock.OfferStockGateway;
import com.sayohno.marketing.coupon.stock.PendingHoldMember;
import com.sayohno.marketing.coupon.stock.StockDecision;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单进程测试用的库存闸门，语义严格对齐领券与预扣前置 Lua。生产配置不会注册它。
 */
public class MemoryOfferStockGateway implements OfferStockGateway {
    private final Map<Long, State> states = new ConcurrentHashMap<>();
    private final Map<Long, Integer> holds = new ConcurrentHashMap<>();
    private final Map<Long, Map<Long, Integer>> templateUsers = new ConcurrentHashMap<>();
    private final Map<Long, State> allocations = new ConcurrentHashMap<>();
    private final Map<String, HoldMark> allocationHolds = new ConcurrentHashMap<>();
    private final Map<String, IdemEntry> idemEntries = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Long>> pendingHolds = new ConcurrentHashMap<>();
    private final Map<String, Long> epochs = new ConcurrentHashMap<>();
    private final Map<String, Long> missMarks = new ConcurrentHashMap<>();
    private final Map<String, LockEntry> rebuildLocks = new ConcurrentHashMap<>();

    @Override
    public synchronized StockDecision tryAcquire(long templateId, long userId, int limit, int dbStock, long ttlSeconds, long claimRequestId) {
        Integer held = holds.get(claimRequestId);
        if (held != null) {
            return new StockDecision(StockDecision.RESERVED, held);
        }
        if (dbStock < 0 && !states.containsKey(templateId)) {
            return new StockDecision(StockDecision.NEEDS_STOCK, 0);
        }
        State state = states.computeIfAbsent(templateId, ignored -> new State(dbStock));
        if (state.stock <= 0) {
            return new StockDecision(StockDecision.SOLD_OUT, 0);
        }
        int current = templateCount(templateId, userId);
        if (current >= limit) {
            return new StockDecision(StockDecision.QUOTA_EXCEEDED, current);
        }
        int next = current + 1;
        templateUsers(templateId).put(userId, next);
        state.stock--;
        holds.put(claimRequestId, next);
        return new StockDecision(StockDecision.RESERVED, next);
    }

    @Override
    public synchronized int compensate(long templateId, long userId, int claimSeq, long claimRequestId) {
        Integer held = holds.get(claimRequestId);
        if (held == null || held != claimSeq) {
            return 0;
        }
        Map<Long, Integer> counts = templateUsers.get(templateId);
        if (counts != null) {
            int current = counts.getOrDefault(userId, 0);
            if (current > 0) {
                counts.put(userId, current - 1);
            }
        }
        State state = states.get(templateId);
        if (state != null) {
            state.stock++;
        }
        holds.remove(claimRequestId);
        return 1;
    }

    @Override
    public synchronized Integer readHold(long templateId, long claimRequestId) {
        return holds.get(claimRequestId);
    }

    @Override
    public synchronized void releaseHold(long templateId, long claimRequestId) {
        holds.remove(claimRequestId);
    }

    @Override
    public synchronized void invalidatePlanStock(long templateId) {
        states.remove(templateId);
    }

    @Override
    public synchronized StockDecision tryAcquireAllocation(long inventoryId, long templateId, long userId, int allocationLimit,
                                                           int templateLimit, int dbRemaining, long ttlSeconds, long claimRequestId) {
        String key = holdKey(inventoryId, claimRequestId);
        HoldMark held = allocationHolds.get(key);
        if (held != null) {
            return new StockDecision(StockDecision.RESERVED, held.templateCount(), held.allocCount());
        }
        if (dbRemaining < 0 && !allocations.containsKey(inventoryId)) {
            return new StockDecision(StockDecision.NEEDS_STOCK, 0, 0);
        }
        State state = allocations.computeIfAbsent(inventoryId, ignored -> new State(dbRemaining));
        int templateCurrent = templateCount(templateId, userId);
        int allocCurrent = state.counts.getOrDefault(userId, 0);
        if (allocCurrent >= allocationLimit || templateCurrent >= templateLimit) {
            return new StockDecision(StockDecision.QUOTA_EXCEEDED, templateCurrent, allocCurrent);
        }
        if (state.stock <= 0) {
            return new StockDecision(StockDecision.SOLD_OUT, 0, 0);
        }
        int templateNext = templateCurrent + 1;
        int allocNext = allocCurrent + 1;
        templateUsers(templateId).put(userId, templateNext);
        state.counts.put(userId, allocNext);
        state.stock--;
        allocationHolds.put(key, new HoldMark(templateNext, allocNext));
        return new StockDecision(StockDecision.RESERVED, templateNext, allocNext);
    }

    @Override
    public synchronized int compensateAllocation(long inventoryId, long templateId, long userId, int templateCount, int allocCount, long claimRequestId) {
        String key = holdKey(inventoryId, claimRequestId);
        HoldMark held = allocationHolds.get(key);
        if (held == null || held.templateCount() != templateCount || held.allocCount() != allocCount) {
            return 0;
        }
        Map<Long, Integer> template = templateUsers.get(templateId);
        if (template != null) {
            int current = template.getOrDefault(userId, 0);
            if (current > 0) {
                template.put(userId, current - 1);
            }
        }
        State state = allocations.get(inventoryId);
        if (state != null) {
            int current = state.counts.getOrDefault(userId, 0);
            if (current > 0) {
                state.counts.put(userId, current - 1);
            }
            state.stock++;
        }
        allocationHolds.remove(key);
        return 1;
    }

    @Override
    public synchronized HoldMark readAllocationHold(long templateId, long inventoryId, long claimRequestId) {
        return allocationHolds.get(holdKey(inventoryId, claimRequestId));
    }

    @Override
    public synchronized void releaseAllocationHold(long templateId, long inventoryId, long claimRequestId) {
        allocationHolds.remove(holdKey(inventoryId, claimRequestId));
    }

    @Override
    public synchronized void increaseAllocationIfPresent(long templateId, long inventoryId, int delta) {
        State state = allocations.get(inventoryId);
        if (state != null) {
            state.stock += delta;
        }
    }

    @Override
    public synchronized void decreaseAllocationIfPresent(long templateId, long inventoryId, int delta) {
        State state = allocations.get(inventoryId);
        if (state == null) {
            if (countPendingHolds(templateId, inventoryId) > 0) {
                throw new BizException(ErrorCode.CONFLICT, "投放缓存库存缺失且存在在途预扣，不能减少");
            }
            return;
        }
        if (state.stock < delta) {
            throw new BizException(ErrorCode.CONFLICT, "投放缓存库存不足，不能减少");
        }
        state.stock -= delta;
    }

    @Override
    public synchronized void deleteAllocation(long templateId, long inventoryId) {
        allocations.remove(inventoryId);
        bumpAllocationEpoch(templateId, inventoryId);
    }

    @Override
    public synchronized Integer readAllocationRemaining(long templateId, long inventoryId) {
        State state = allocations.get(inventoryId);
        return state == null ? null : Math.max(0, state.stock);
    }

    @Override
    public synchronized HoldReservation reserveAllocationHold(long inventoryId, long templateId, long userId, int allocationLimit,
                                                              int templateLimit, int dbRemaining, long ttlSeconds, String requestId,
                                                              String requestHash, String attrHash, String issuerScope,
                                                              long ticketId, long leaseMillis, String expectedEpoch) {
        String idemKey = idemKey(templateId, inventoryId, userId, requestId);
        String safeAttr = nonNull(attrHash);
        IdemEntry existing = activeIdem(idemKey);
        if (existing != null) {
            if (!Objects.equals(existing.requestHash, nonNull(requestHash))
                    || !Objects.equals(existing.attrHash, safeAttr)) {
                return new HoldReservation(StockDecision.CONFLICT, 0, 0, existing.ticketId, existing.state, null, null, null);
            }
            if (!CachedClaimState.STATE_FAILED.equals(existing.state)) {
                return new HoldReservation(StockDecision.REPLAY, existing.planSeq, existing.invSeq,
                        existing.ticketId, existing.state, existing.voucherId, existing.failureReason, existing.couponJson);
            }
        }
        State state = allocations.get(inventoryId);
        if (state == null) {
            if (dbRemaining < 0) {
                return new HoldReservation(StockDecision.NEEDS_STOCK, 0, 0, null, "", null, null, null);
            }
            String curEpoch = readAllocationEpoch(templateId, inventoryId);
            String expected = expectedEpoch == null || expectedEpoch.isBlank() ? "0" : expectedEpoch;
            if (!curEpoch.equals(expected)) {
                return new HoldReservation(StockDecision.NEEDS_STOCK, 0, 0, null, "", null, null, null);
            }
            state = new State(dbRemaining);
            allocations.put(inventoryId, state);
        }
        if (state.stock <= 0) {
            return new HoldReservation(StockDecision.SOLD_OUT, 0, 0, null, "", null, null, null);
        }
        int templateCurrent = templateCount(templateId, userId);
        int allocCurrent = state.counts.getOrDefault(userId, 0);
        if (allocCurrent >= allocationLimit || templateCurrent >= templateLimit) {
            return new HoldReservation(StockDecision.QUOTA_EXCEEDED, templateCurrent, allocCurrent, null, "", null, null, null);
        }
        int planNext = templateCurrent + 1;
        int invNext = allocCurrent + 1;
        templateUsers(templateId).put(userId, planNext);
        state.counts.put(userId, invNext);
        state.stock--;
        allocationHolds.put(holdKey(inventoryId, ticketId), new HoldMark(planNext, invNext));

        long nowMs = System.currentTimeMillis();
        long idemExpireAt = nowMs + Math.max(300L, ttlSeconds) * 1000L;
        idemEntries.put(idemKey, new IdemEntry(
                nonNull(requestHash), safeAttr, nonNull(issuerScope), ticketId,
                CachedClaimState.STATE_HOLD, planNext, invNext, null, null, null, idemExpireAt));

        String member = PendingHoldMember.encode(userId, ticketId, requestId);
        pendingMap(templateId, inventoryId).put(member, nowMs + Math.max(1000L, leaseMillis));
        return new HoldReservation(StockDecision.RESERVED, planNext, invNext, ticketId, CachedClaimState.STATE_HOLD, null, null, null);
    }

    @Override
    public synchronized int commitAllocationHold(long templateId, long inventoryId, long userId, String requestId, long ticketId, long ttlSeconds) {
        pendingMap(templateId, inventoryId).remove(PendingHoldMember.encode(userId, ticketId, requestId));
        String idemKey = idemKey(templateId, inventoryId, userId, requestId);
        IdemEntry entry = activeIdem(idemKey);
        if (entry != null && Objects.equals(entry.ticketId, ticketId) && CachedClaimState.STATE_HOLD.equals(entry.state)) {
            entry.state = CachedClaimState.STATE_RESERVED;
            entry.expireAtMs = System.currentTimeMillis() + Math.max(300L, ttlSeconds) * 1000L;
            return 1;
        }
        return 0;
    }

    @Override
    public synchronized int releaseAllocationHold(long inventoryId, long templateId, long userId, String requestId, long ticketId,
                                                  String failureReason, long failTtlSeconds, boolean markFailedInIdem) {
        pendingMap(templateId, inventoryId).remove(PendingHoldMember.encode(userId, ticketId, requestId));
        String hKey = holdKey(inventoryId, ticketId);
        HoldMark held = allocationHolds.get(hKey);
        if (held == null) {
            return 0;
        }
        String idemKey = idemKey(templateId, inventoryId, userId, requestId);
        IdemEntry entry = activeIdem(idemKey);
        if (entry != null && Objects.equals(entry.ticketId, ticketId) && CachedClaimState.STATE_SUCCEEDED.equals(entry.state)) {
            allocationHolds.remove(hKey);
            return 0;
        }
        Map<Long, Integer> template = templateUsers.get(templateId);
        if (template != null) {
            int current = template.getOrDefault(userId, 0);
            if (current > 0) {
                template.put(userId, current - 1);
            }
        }
        State state = allocations.get(inventoryId);
        if (state != null) {
            int current = state.counts.getOrDefault(userId, 0);
            if (current > 0) {
                state.counts.put(userId, current - 1);
            }
            state.stock++;
        }
        allocationHolds.remove(hKey);
        if (entry != null && Objects.equals(entry.ticketId, ticketId)) {
            if (markFailedInIdem) {
                entry.state = CachedClaimState.STATE_FAILED;
                entry.failureReason = failureReason == null || failureReason.isBlank() ? null : failureReason;
                entry.voucherId = null;
                entry.couponJson = null;
                entry.expireAtMs = System.currentTimeMillis() + Math.max(60L, failTtlSeconds) * 1000L;
            } else {
                idemEntries.remove(idemKey);
            }
        }
        return 1;
    }

    @Override
    public synchronized int finishAllocationHold(long templateId, long inventoryId, long userId, String requestId, long ticketId,
                                                 long voucherId, String couponJson, String requestHash, String attrHash,
                                                 String issuerScope, int planSeq, int invSeq, long ttlSeconds) {
        allocationHolds.remove(holdKey(inventoryId, ticketId));
        pendingMap(templateId, inventoryId).remove(PendingHoldMember.encode(userId, ticketId, requestId));
        String idemKey = idemKey(templateId, inventoryId, userId, requestId);
        IdemEntry existing = activeIdem(idemKey);
        if (existing == null || Objects.equals(existing.ticketId, ticketId)) {
            long expireAt = System.currentTimeMillis() + Math.max(600L, ttlSeconds) * 1000L;
            idemEntries.put(idemKey, new IdemEntry(
                    nonNull(requestHash), nonNull(attrHash), nonNull(issuerScope), ticketId,
                    CachedClaimState.STATE_SUCCEEDED, planSeq, invSeq, voucherId, null, blankToNull(couponJson), expireAt));
            return 1;
        }
        return 0;
    }

    @Override
    public synchronized int backfillClaimStatus(long templateId, long inventoryId, long userId, String requestId, long ticketId,
                                                String targetState, String requestHash, String attrHash, String issuerScope,
                                                int planSeq, int invSeq, Long voucherId, String couponJson,
                                                String failureReason, long ttlSeconds) {
        int targetRank = stateRank(targetState);
        if (targetRank == 0) {
            return 0;
        }
        String idemKey = idemKey(templateId, inventoryId, userId, requestId);
        IdemEntry cur = activeIdem(idemKey);
        if (cur != null) {
            if (!Objects.equals(cur.ticketId, ticketId)) {
                return 0;
            }
            if (targetRank <= stateRank(cur.state)) {
                return 0;
            }
        }
        long expireAt = System.currentTimeMillis() + Math.max(60L, ttlSeconds) * 1000L;
        Long vid = CachedClaimState.STATE_SUCCEEDED.equals(targetState) ? voucherId : null;
        String cJson = CachedClaimState.STATE_SUCCEEDED.equals(targetState) ? blankToNull(couponJson) : null;
        String reason = CachedClaimState.STATE_FAILED.equals(targetState) ? blankToNull(failureReason) : null;
        idemEntries.put(idemKey, new IdemEntry(
                nonNull(requestHash), nonNull(attrHash), nonNull(issuerScope), ticketId,
                targetState, planSeq, invSeq, vid, reason, cJson, expireAt));
        return 1;
    }

    @Override
    public synchronized CachedClaimState readIdemState(long templateId, long inventoryId, long userId, String requestId) {
        IdemEntry entry = activeIdem(idemKey(templateId, inventoryId, userId, requestId));
        if (entry == null) {
            return null;
        }
        return new CachedClaimState(
                entry.requestHash, entry.attrHash, entry.issuerScope, entry.ticketId,
                entry.state, entry.planSeq, entry.invSeq, entry.voucherId, entry.failureReason, entry.couponJson);
    }

    @Override
    public synchronized boolean isClaimMissCached(long templateId, long inventoryId, long userId, String requestId) {
        String key = idemKey(templateId, inventoryId, userId, requestId);
        Long expireAt = missMarks.get(key);
        if (expireAt == null) {
            return false;
        }
        if (expireAt <= System.currentTimeMillis()) {
            missMarks.remove(key);
            return false;
        }
        return true;
    }

    @Override
    public synchronized void markClaimMissCached(long templateId, long inventoryId, long userId, String requestId, long ttlSeconds) {
        missMarks.put(idemKey(templateId, inventoryId, userId, requestId),
                System.currentTimeMillis() + Math.max(1L, ttlSeconds) * 1000L);
    }

    @Override
    public synchronized long countPendingHolds(long templateId, long inventoryId) {
        Map<String, Long> map = pendingHolds.get(scopeKey(templateId, inventoryId));
        return map == null ? 0L : map.size();
    }

    @Override
    public synchronized List<PendingHoldMember> scanExpiredPendingHolds(long templateId, long inventoryId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Map<String, Long> map = pendingHolds.get(scopeKey(templateId, inventoryId));
        if (map == null || map.isEmpty()) {
            return List.of();
        }
        long nowMs = System.currentTimeMillis();
        List<Map.Entry<String, Long>> due = map.entrySet().stream()
                .filter(entry -> entry.getValue() <= nowMs)
                .sorted(Comparator.comparingLong(Map.Entry::getValue))
                .limit(limit)
                .toList();
        List<PendingHoldMember> result = new ArrayList<>(due.size());
        for (Map.Entry<String, Long> entry : due) {
            result.add(PendingHoldMember.parse(entry.getKey()));
        }
        return result;
    }

    @Override
    public synchronized void removePendingHold(long templateId, long inventoryId, PendingHoldMember member) {
        if (member == null) {
            return;
        }
        Map<String, Long> map = pendingHolds.get(scopeKey(templateId, inventoryId));
        if (map != null) {
            map.remove(member.encode());
        }
    }

    @Override
    public synchronized String readAllocationEpoch(long templateId, long inventoryId) {
        return Long.toString(epochs.getOrDefault(scopeKey(templateId, inventoryId), 0L));
    }

    @Override
    public synchronized long bumpAllocationEpoch(long templateId, long inventoryId) {
        return epochs.merge(scopeKey(templateId, inventoryId), 1L, Long::sum);
    }

    @Override
    public synchronized boolean tryAcquireRebuildLock(long templateId, long inventoryId, String ownerToken, long leaseMillis) {
        String key = scopeKey(templateId, inventoryId);
        long now = System.currentTimeMillis();
        LockEntry current = rebuildLocks.get(key);
        if (current != null && current.expireAtMs > now) {
            return false;
        }
        rebuildLocks.put(key, new LockEntry(ownerToken, now + Math.max(500L, leaseMillis)));
        return true;
    }

    @Override
    public synchronized void releaseRebuildLock(long templateId, long inventoryId, String ownerToken) {
        String key = scopeKey(templateId, inventoryId);
        LockEntry current = rebuildLocks.get(key);
        if (current != null && Objects.equals(current.ownerToken, ownerToken)) {
            rebuildLocks.remove(key);
        }
    }

    /** 测试辅助：允许单测模拟 pending ZSet 过期以便立刻触发 Sweeper 回收验证。 */
    public synchronized void expirePendingHoldsForTest(long templateId, long inventoryId) {
        Map<String, Long> map = pendingHolds.get(scopeKey(templateId, inventoryId));
        if (map != null) {
            long past = System.currentTimeMillis() - 1_000L;
            map.replaceAll((k, v) -> past);
        }
    }

    /** 测试辅助：允许单测模拟 K5 驱逐或清理。 */
    public synchronized void evictIdemForTest(long templateId, long inventoryId, long userId, String requestId) {
        idemEntries.remove(idemKey(templateId, inventoryId, userId, requestId));
    }

    private IdemEntry activeIdem(String key) {
        IdemEntry entry = idemEntries.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expireAtMs <= System.currentTimeMillis()) {
            idemEntries.remove(key);
            return null;
        }
        return entry;
    }

    private Map<String, Long> pendingMap(long templateId, long inventoryId) {
        return pendingHolds.computeIfAbsent(scopeKey(templateId, inventoryId), ignored -> new ConcurrentHashMap<>());
    }

    private int templateCount(long templateId, long userId) {
        return templateUsers.getOrDefault(templateId, Map.of()).getOrDefault(userId, 0);
    }

    private Map<Long, Integer> templateUsers(long templateId) {
        return templateUsers.computeIfAbsent(templateId, ignored -> new ConcurrentHashMap<>());
    }

    private static int stateRank(String st) {
        if (CachedClaimState.STATE_HOLD.equals(st)) return 1;
        if (CachedClaimState.STATE_RESERVED.equals(st)) return 2;
        if (CachedClaimState.STATE_SUCCEEDED.equals(st) || CachedClaimState.STATE_FAILED.equals(st)) return 3;
        return 0;
    }

    private static String holdKey(long inventoryId, long claimRequestId) {
        return inventoryId + ":" + claimRequestId;
    }

    private static String scopeKey(long templateId, long inventoryId) {
        return templateId + ":" + inventoryId;
    }

    private static String idemKey(long templateId, long inventoryId, long userId, String requestId) {
        return templateId + ":" + inventoryId + ":" + userId + ":" + RequestHashes.sha256(requestId.trim());
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static final class State {
        private int stock;
        private final Map<Long, Integer> counts = new ConcurrentHashMap<>();

        private State(int stock) {
            this.stock = stock;
        }
    }

    private static final class IdemEntry {
        private final String requestHash;
        private final String attrHash;
        private final String issuerScope;
        private final Long ticketId;
        private String state;
        private final int planSeq;
        private final int invSeq;
        private Long voucherId;
        private String failureReason;
        private String couponJson;
        private long expireAtMs;

        private IdemEntry(String requestHash, String attrHash, String issuerScope, Long ticketId, String state,
                          int planSeq, int invSeq, Long voucherId, String failureReason, String couponJson, long expireAtMs) {
            this.requestHash = requestHash;
            this.attrHash = attrHash;
            this.issuerScope = issuerScope;
            this.ticketId = ticketId;
            this.state = state;
            this.planSeq = planSeq;
            this.invSeq = invSeq;
            this.voucherId = voucherId;
            this.failureReason = failureReason;
            this.couponJson = couponJson;
            this.expireAtMs = expireAtMs;
        }
    }

    private record LockEntry(String ownerToken, long expireAtMs) {
    }
}
