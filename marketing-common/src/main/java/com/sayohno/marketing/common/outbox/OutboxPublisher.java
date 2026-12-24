package com.sayohno.marketing.common.outbox;

import com.sayohno.marketing.common.config.MarketingProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxEventMapper mapper;
    private final OutboxTransport transport;
    private final MarketingProperties properties;
    private final Counter deliveredCounter;
    private final Counter failedCounter;

    private final AtomicBoolean wakeupRunning = new AtomicBoolean(false);
    private final AtomicBoolean wakeupPending = new AtomicBoolean(false);
    private volatile ExecutorService dispatchExecutor;
    private volatile ExecutorService wakeupExecutor;
    private volatile long lastFullBatchAtMs;

    public OutboxPublisher(OutboxEventMapper mapper, OutboxTransport transport, MarketingProperties properties) {
        this(mapper, transport, properties, null);
    }

    @Autowired
    public OutboxPublisher(OutboxEventMapper mapper,
                           OutboxTransport transport,
                           MarketingProperties properties,
                           ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.mapper = mapper;
        this.transport = transport;
        this.properties = properties;
        MeterRegistry registry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        this.deliveredCounter = registry == null ? null : Counter.builder("marketing.outbox.delivered")
                .description("Outbox 投递成功消息数")
                .register(registry);
        this.failedCounter = registry == null ? null : Counter.builder("marketing.outbox.failed")
                .description("Outbox 投递失败进入重试或死信数")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${OUTBOX_PUBLISH_DELAY:200}")
    public void scheduled() {
        if (properties.getOutbox().isPublishEnabled()) {
            publishCycle();
        }
    }

    /**
     * 事务提交后事件驱动即时唤醒 Outbox 投递，消除固定轮询间隔空等；
     * 内置 CAS 防重入与双检机制，避免高并发写入风暴淹没调度线程。
     */
    public void triggerAsync() {
        if (!properties.getOutbox().isPublishEnabled() || !properties.getOutbox().isImmediateWakeupEnabled()) {
            return;
        }
        wakeupPending.set(true);
        if (!wakeupRunning.compareAndSet(false, true)) {
            return;
        }
        wakeupExecutor().execute(this::drainWakeupLoop);
    }

    private void drainWakeupLoop() {
        try {
            while (wakeupPending.getAndSet(false)) {
                publishCycle();
            }
        } catch (RuntimeException exception) {
            log.warn("Outbox 即时唤醒投递异常，等待定时调度兜底", exception);
        } finally {
            wakeupRunning.set(false);
            if (wakeupPending.get() && wakeupRunning.compareAndSet(false, true)) {
                wakeupExecutor().execute(this::drainWakeupLoop);
            }
        }
    }

    /**
     * 零查库返回建议前端下一次轮询间隔（ms）：仅在近期存在满批积压时输出反压提示。
     */
    public long recommendedPollAfterMs() {
        long lastFull = this.lastFullBatchAtMs;
        if (lastFull > 0 && System.currentTimeMillis() - lastFull < 3_000L) {
            return 1_500L;
        }
        return 0L;
    }

    /**
     * 单轮连续批量投递：每批拉取 batchSize 条，若本批满载则继续拉取，直到队列见底或达到 maxPerCycle 上限。
     */
    public int publishCycle() {
        int batchSize = Math.max(1, properties.getOutbox().getBatchSize());
        int maxPerCycle = Math.max(batchSize, properties.getOutbox().getMaxPerCycle());
        int totalDelivered = 0;
        int totalProcessed = 0;
        while (totalProcessed < maxPerCycle) {
            int limit = Math.min(batchSize, maxPerCycle - totalProcessed);
            BatchOutcome outcome = publishBatch(limit);
            totalDelivered += outcome.delivered();
            totalProcessed += outcome.fetched();
            if (outcome.fetched() < limit) {
                break;
            }
            this.lastFullBatchAtMs = System.currentTimeMillis();
        }
        return totalDelivered;
    }

    public int publishDue(int limit) {
        return publishBatch(limit).delivered();
    }

    private BatchOutcome publishBatch(int limit) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime stale = now.minus(properties.getOutbox().getSendingLease());
        List<OutboxEvent> due = mapper.findDue(now, stale, limit);
        if (due == null || due.isEmpty()) {
            return new BatchOutcome(0, 0);
        }
        List<OutboxEvent> claimed = claimBatchEvents(due, now, stale);
        if (claimed.isEmpty()) {
            return new BatchOutcome(due.size(), 0);
        }
        List<Long> sentIds = dispatchClaimed(claimed);
        if (!sentIds.isEmpty()) {
            LocalDateTime sentAt = LocalDateTime.now();
            try {
                mapper.markSentBatch(sentIds, sentAt);
            } catch (RuntimeException ignored) {
                // 批量更新异常时降级逐条确认，确保已投递状态不丢失。
                for (Long sentId : sentIds) {
                    mapper.markSent(sentId, sentAt);
                }
            }
            if (deliveredCounter != null) {
                deliveredCounter.increment(sentIds.size());
            }
        }
        return new BatchOutcome(due.size(), sentIds.size());
    }

    private List<OutboxEvent> claimBatchEvents(List<OutboxEvent> due, LocalDateTime now, LocalDateTime stale) {
        List<Long> dueIds = new ArrayList<>(due.size());
        for (OutboxEvent event : due) {
            dueIds.add(event.getId());
        }
        String claimToken = UUID.randomUUID().toString().replace("-", "");
        int claimedCount = mapper.claimBatch(dueIds, claimToken, now, stale);
        if (claimedCount <= 0) {
            return List.of();
        }
        if (claimedCount >= due.size()) {
            return due;
        }
        // 多实例并发碰撞仅抢到部分行时，按 claim_token 精确过滤归属本实例的子集。
        List<Long> ownedIdList = mapper.findClaimedIds(dueIds, claimToken);
        if (ownedIdList == null || ownedIdList.isEmpty()) {
            return List.of();
        }
        Set<Long> ownedIds = new HashSet<>(ownedIdList);
        List<OutboxEvent> owned = new ArrayList<>(ownedIds.size());
        for (OutboxEvent event : due) {
            if (ownedIds.contains(event.getId())) {
                owned.add(event);
            }
        }
        return owned;
    }

    private List<Long> dispatchClaimed(List<OutboxEvent> claimed) {
        if (transport.supportsBatchDispatch()) {
            return dispatchViaBatchTransport(claimed);
        }
        int concurrency = Math.max(1, properties.getOutbox().getDispatchConcurrency());
        if (claimed.size() <= 1 || concurrency <= 1) {
            return dispatchSequentially(claimed);
        }
        // 按分片键（优先 userId，其次 aggregateId）哈希分桶：同用户严格串行保序，跨用户并行吞吐。
        List<List<OutboxEvent>> buckets = new ArrayList<>(concurrency);
        for (int i = 0; i < concurrency; i++) {
            buckets.add(null);
        }
        int nonEmptyBuckets = 0;
        for (OutboxEvent event : claimed) {
            int shard = Math.floorMod(extractShardKey(event).hashCode(), concurrency);
            List<OutboxEvent> bucket = buckets.get(shard);
            if (bucket == null) {
                bucket = new ArrayList<>();
                buckets.set(shard, bucket);
                nonEmptyBuckets++;
            }
            bucket.add(event);
        }
        if (nonEmptyBuckets <= 1) {
            return dispatchSequentially(claimed);
        }
        ExecutorService executor = dispatchExecutor(concurrency);
        List<CompletableFuture<List<Long>>> futures = new ArrayList<>(nonEmptyBuckets);
        for (List<OutboxEvent> bucket : buckets) {
            if (bucket != null && !bucket.isEmpty()) {
                futures.add(CompletableFuture.supplyAsync(() -> dispatchSequentially(bucket), executor));
            }
        }
        List<Long> sentIds = new ArrayList<>(claimed.size());
        for (CompletableFuture<List<Long>> future : futures) {
            sentIds.addAll(future.join());
        }
        return sentIds;
    }

    private List<Long> dispatchViaBatchTransport(List<OutboxEvent> claimed) {
        try {
            transport.dispatchBatch(claimed);
            List<Long> sentIds = new ArrayList<>(claimed.size());
            for (OutboxEvent event : claimed) {
                sentIds.add(event.getId());
            }
            return sentIds;
        } catch (RuntimeException exception) {
            log.warn("Outbox 批量发送失败，降级逐条投递隔离故障消息。size={}", claimed.size(), exception);
            return dispatchSequentially(claimed);
        }
    }

    private List<Long> dispatchSequentially(List<OutboxEvent> events) {
        List<Long> sentIds = new ArrayList<>(events.size());
        for (OutboxEvent event : events) {
            try {
                transport.dispatch(event);
                sentIds.add(event.getId());
            } catch (RuntimeException exception) {
                recordFailure(event, exception);
            }
        }
        return sentIds;
    }

    private void recordFailure(OutboxEvent event, RuntimeException exception) {
        if (failedCounter != null) {
            failedCounter.increment();
        }
        String message = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        LocalDateTime now = LocalDateTime.now();
        mapper.markRetry(event.getId(), now,
                now.plus(properties.getOutbox().getRetryDelay()),
                message, properties.getOutbox().getMaxRetries());
    }

    /**
     * 轻量提取分片键：优先解析 payload 中的 userId（保障同用户异步发券严格串行分配 claim_seq），
     * 缺省回退至 aggregateId 或事件主键，零 JSON 树对象分配。
     */
    static String extractShardKey(OutboxEvent event) {
        String payload = event.getPayload();
        if (payload != null && !payload.isEmpty()) {
            String userId = extractJsonLongField(payload, "\"userId\"");
            if (userId != null) {
                return "u:" + userId;
            }
        }
        if (event.getAggregateId() != null && !event.getAggregateId().isBlank()) {
            return "a:" + event.getAggregateId();
        }
        return "e:" + event.getId();
    }

    private static String extractJsonLongField(String json, String keyToken) {
        int keyIdx = json.indexOf(keyToken);
        if (keyIdx < 0) {
            return null;
        }
        int len = json.length();
        int i = keyIdx + keyToken.length();
        while (i < len && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        if (i >= len || json.charAt(i) != ':') {
            return null;
        }
        i++;
        while (i < len && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        boolean quoted = i < len && json.charAt(i) == '"';
        if (quoted) {
            i++;
        }
        int start = i;
        if (i < len && json.charAt(i) == '-') {
            i++;
        }
        while (i < len && Character.isDigit(json.charAt(i))) {
            i++;
        }
        if (i == start || (i == start + 1 && json.charAt(start) == '-')) {
            return null;
        }
        return json.substring(start, i);
    }

    private ExecutorService dispatchExecutor(int concurrency) {
        ExecutorService current = dispatchExecutor;
        if (current != null && !current.isShutdown()) {
            return current;
        }
        synchronized (this) {
            if (dispatchExecutor == null || dispatchExecutor.isShutdown()) {
                int threads = Math.max(2, concurrency);
                AtomicInteger seq = new AtomicInteger(1);
                ThreadFactory factory = runnable -> {
                    Thread thread = new Thread(runnable, "outbox-dispatch-" + seq.getAndIncrement());
                    thread.setDaemon(true);
                    return thread;
                };
                ThreadPoolExecutor pool = new ThreadPoolExecutor(
                        threads, threads, 60L, TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(Math.max(64, threads * 8)),
                        factory,
                        new ThreadPoolExecutor.CallerRunsPolicy());
                pool.allowCoreThreadTimeOut(true);
                dispatchExecutor = pool;
            }
            return dispatchExecutor;
        }
    }

    private ExecutorService wakeupExecutor() {
        ExecutorService current = wakeupExecutor;
        if (current != null && !current.isShutdown()) {
            return current;
        }
        synchronized (this) {
            if (wakeupExecutor == null || wakeupExecutor.isShutdown()) {
                wakeupExecutor = Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "outbox-wakeup");
                    thread.setDaemon(true);
                    return thread;
                });
            }
            return wakeupExecutor;
        }
    }

    @PreDestroy
    public void shutdown() {
        shutdownPool(wakeupExecutor);
        shutdownPool(dispatchExecutor);
    }

    private static void shutdownPool(ExecutorService pool) {
        if (pool == null) {
            return;
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
    }

    private record BatchOutcome(int fetched, int delivered) {
    }

    public void markDead(String eventId, String error) {
        String message = error == null ? "死信" : error;
        if (message.length() > 500) {
            message = message.substring(0, 500);
        }
        mapper.markDead(eventId, message, LocalDateTime.now());
    }
}
