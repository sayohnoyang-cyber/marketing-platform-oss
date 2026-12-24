package com.sayohno.marketing.campaign.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.sayohno.marketing.campaign.dao.entity.CampaignVisit;
import com.sayohno.marketing.campaign.dao.mapper.CampaignVisitMapper;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.hash.RequestHashes;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 活动落地页访问记录器（预生成雪花 visitId + 有界异步队列 200ms 批量刷盘 + 停机排空 + 归因溢出幂等补录）：
 * 1. 生产启用 Redis 且 asyncVisitRecord=true 时，/visit、/entry 仅非阻塞入队，后台单线程每 200ms 多值批量 INSERT IGNORE 落库；
 * 2. 无 Redis 单测或显式关闭 asyncVisitRecord 时同步落库，保障存量报表与测试契约立即可读；
 * 3. 提供 backfillVisitIfAbsent，供领券归因在消费快于刷盘或极端队列溢出时幂等补录 campaign_visit，确保总览转化率 100% 不丢。
 */
@Service
public class CampaignVisitRecorder {
    private static final Logger log = LoggerFactory.getLogger(CampaignVisitRecorder.class);
    private static final int FLUSH_LIMIT_PER_ROUND = 2_000;

    private final CampaignVisitMapper visitMapper;
    private final MarketingProperties properties;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final BlockingQueue<PendingVisit> visitQueue;
    private final AtomicLong droppedVisits = new AtomicLong();
    private final ScheduledExecutorService flushExecutor;

    public CampaignVisitRecorder(CampaignVisitMapper visitMapper,
                                 MarketingProperties properties,
                                 PlatformTransactionManager transactionManager,
                                 Clock clock) {
        this(visitMapper, properties, transactionManager, clock, null);
    }

    @Autowired
    public CampaignVisitRecorder(CampaignVisitMapper visitMapper,
                                 MarketingProperties properties,
                                 PlatformTransactionManager transactionManager,
                                 Clock clock,
                                 ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this.visitMapper = visitMapper;
        this.properties = properties;
        this.transactionTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        this.clock = clock;
        int capacity = Math.max(100, properties.getCampaign().getVisitQueueCapacity());
        this.visitQueue = new ArrayBlockingQueue<>(capacity);
        MeterRegistry registry = meterRegistryProvider == null ? null : meterRegistryProvider.getIfAvailable();
        if (registry != null) {
            Gauge.builder("marketing.campaign.visit.queue.size", visitQueue, BlockingQueue::size)
                    .description("活动落地页访问异步缓冲队列当前积压条数")
                    .register(registry);
            FunctionCounter.builder("marketing.campaign.visit.dropped", droppedVisits, AtomicLong::get)
                    .description("活动落地页访问异步缓冲队列溢出丢弃条数")
                    .register(registry);
        }
        if (properties.getCampaign().isAsyncVisitRecord()) {
            this.flushExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "campaign-visit-flush");
                thread.setDaemon(true);
                return thread;
            });
            this.flushExecutor.scheduleWithFixedDelay(this::flushSafely, 200, 200, TimeUnit.MILLISECONDS);
        } else {
            this.flushExecutor = null;
        }
    }

    /**
     * 预生成全局唯一雪花 visitId，在写库之前即可签入 HMAC 访问凭证与归因上下文。
     */
    public long nextVisitId() {
        return IdWorker.getId();
    }

    /**
     * 判断当前是否走异步批量落库：生产开启 Redis 且 asyncVisitRecord=true 时启用，无 Redis 测试模式自动同步落库。
     */
    public boolean isAsyncEnabled() {
        return properties.getCampaign().isAsyncVisitRecord() && properties.getRedis().isEnabled();
    }

    /**
     * 记录落地页访问：异步模式非阻塞入队，同步模式立即落库。
     */
    public void record(CampaignVisit visit) {
        LocalDateTime now = LocalDateTime.now(clock);
        if (visit.getId() == null) {
            visit.setId(nextVisitId());
        }
        if (visit.getValidFlag() == null) {
            visit.setValidFlag(1);
        }
        if (visit.getCreateTime() == null) {
            visit.setCreateTime(now);
        }
        if (visit.getUpdateTime() == null) {
            visit.setUpdateTime(now);
        }
        if (isAsyncEnabled()) {
            enqueue(new PendingVisit(visit, false));
            return;
        }
        visitMapper.insertIgnoreOne(visit);
    }

    /**
     * 匿名凭证首次绑定用户后，异步（或同步）补写 campaign_visit.user_id，保障未预约访客与到场率口径准确。
     */
    public void recordUserBinding(long visitId,
                                  long activityId,
                                  Long channelId,
                                  String visitorId,
                                  long userId,
                                  LocalDateTime visitedAt,
                                  LocalDateTime expireAt) {
        LocalDateTime now = LocalDateTime.now(clock);
        CampaignVisit visit = buildBackfillEntity(visitId, activityId, channelId, visitorId, userId, visitedAt, expireAt, now);
        if (isAsyncEnabled()) {
            enqueue(new PendingVisit(visit, true));
            return;
        }
        if (visitMapper.bindUserIfNull(visitId, userId, now) == 0) {
            visitMapper.insertIgnoreOne(visit);
        }
    }

    /**
     * 领券归因侧幂等补录：消费快于 200ms 刷盘或极端队列溢出丢弃时，补齐 campaign_visit 必填列，
     * 保证 CampaignOverviewMapper.convertedVisitors INNER JOIN 100% 命中。
     */
    public void backfillVisitIfAbsent(long visitId,
                                      long activityId,
                                      Long channelId,
                                      String visitorId,
                                      long userId,
                                      LocalDateTime visitedAt,
                                      LocalDateTime expireAt) {
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDateTime effectiveVisitedAt = visitedAt != null ? visitedAt : now;
        LocalDateTime effectiveExpireAt = expireAt != null ? expireAt : effectiveVisitedAt.plusMinutes(30);
        CampaignVisit visit = buildBackfillEntity(visitId, activityId, channelId, visitorId, userId,
                effectiveVisitedAt, effectiveExpireAt, now);
        int inserted = visitMapper.insertIgnoreOne(visit);
        if (inserted == 0) {
            visitMapper.bindUserIfNull(visitId, userId, now);
        }
    }

    /**
     * 批量刷盘缓冲队列中的访问记录与匿名绑定更新。
     */
    public int flushPendingVisits() {
        int batchSize = Math.max(1, properties.getCampaign().getVisitBatchSize());
        int totalFlushed = 0;
        while (totalFlushed < FLUSH_LIMIT_PER_ROUND && !visitQueue.isEmpty()) {
            List<PendingVisit> batch = new ArrayList<>(batchSize);
            visitQueue.drainTo(batch, Math.min(batchSize, FLUSH_LIMIT_PER_ROUND - totalFlushed));
            if (batch.isEmpty()) {
                break;
            }
            try {
                flushBatch(batch);
                totalFlushed += batch.size();
            } catch (RuntimeException exception) {
                for (PendingVisit item : batch) {
                    if (!visitQueue.offer(item)) {
                        long dropped = droppedVisits.incrementAndGet();
                        if (dropped == 1 || dropped % 1000 == 0) {
                            log.warn("活动访问记录重试入队溢出，累计丢弃条数={}", dropped);
                        }
                    }
                }
                log.error("批量刷写活动访问记录失败，已尝试重入缓冲队列。本批条数={}", batch.size(), exception);
                break;
            }
        }
        return totalFlushed;
    }

    public long getDroppedCount() {
        return droppedVisits.get();
    }

    public int getQueueSize() {
        return visitQueue.size();
    }

    private void enqueue(PendingVisit pending) {
        if (!visitQueue.offer(pending)) {
            long dropped = droppedVisits.incrementAndGet();
            if (dropped == 1 || dropped % 1000 == 0) {
                log.warn("活动访问记录缓冲队列已满，累计丢弃条数={}", dropped);
            }
        }
    }

    private void flushBatch(List<PendingVisit> batch) {
        Runnable action = () -> {
            List<CampaignVisit> inserts = new ArrayList<>(batch.size());
            List<PendingVisit> bindings = new ArrayList<>();
            for (PendingVisit item : batch) {
                inserts.add(item.visit());
                if (item.bindUser() && item.visit().getUserId() != null) {
                    bindings.add(item);
                }
            }
            if (!inserts.isEmpty()) {
                visitMapper.insertIgnoreBatch(inserts);
            }
            LocalDateTime now = LocalDateTime.now(clock);
            for (PendingVisit binding : bindings) {
                visitMapper.bindUserIfNull(binding.visit().getId(), binding.visit().getUserId(), now);
            }
        };
        if (transactionTemplate != null) {
            transactionTemplate.executeWithoutResult(status -> action.run());
        } else {
            action.run();
        }
    }

    private static CampaignVisit buildBackfillEntity(long visitId,
                                                     long activityId,
                                                     Long channelId,
                                                     String visitorId,
                                                     long userId,
                                                     LocalDateTime visitedAt,
                                                     LocalDateTime expireAt,
                                                     LocalDateTime now) {
        CampaignVisit visit = new CampaignVisit();
        visit.setId(visitId);
        visit.setVisitTokenHash(RequestHashes.sha256("backfill:" + visitId));
        visit.setActivityId(activityId);
        visit.setChannelId(channelId);
        visit.setVisitorId(visitorId);
        visit.setUserId(userId);
        visit.setVisitedAt(visitedAt);
        visit.setExpireAt(expireAt);
        visit.setValidFlag(1);
        visit.setCreateTime(now);
        visit.setUpdateTime(now);
        return visit;
    }

    private void flushSafely() {
        try {
            flushPendingVisits();
        } catch (RuntimeException exception) {
            log.error("活动访问记录后台刷盘异常", exception);
        }
    }

    @PreDestroy
    public void shutdownVisitQueue() {
        if (flushExecutor != null) {
            flushExecutor.shutdown();
            try {
                flushExecutor.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!visitQueue.isEmpty() && System.nanoTime() < deadline) {
            if (flushPendingVisits() == 0) {
                try {
                    TimeUnit.MILLISECONDS.sleep(200);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (!visitQueue.isEmpty()) {
            log.warn("活动访问记录停机刷盘未完成，剩余 {} 条", visitQueue.size());
        }
    }

    private record PendingVisit(CampaignVisit visit, boolean bindUser) {
    }
}
