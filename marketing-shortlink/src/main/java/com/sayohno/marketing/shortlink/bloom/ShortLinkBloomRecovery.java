package com.sayohno.marketing.shortlink.bloom;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.shortlink.dao.entity.Link;
import com.sayohno.marketing.shortlink.dao.mapper.LinkMapper;
import com.sayohno.marketing.shortlink.redis.ShortLinkRedisKeys;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 短链布隆过滤器启动恢复器：
 * 仅在布隆过滤器尚未初始化时按主键游标分页分批恢复，避免每次重启全表无分页加载引发 OOM 或启动超时。
 */
@Component
@ConditionalOnProperty(prefix = "marketing.redis", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ShortLinkBloomRecovery implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(ShortLinkBloomRecovery.class);
    static final int DEFAULT_BATCH_SIZE = 1_000;

    private final RedissonClient redissonClient;
    private final LinkMapper linkMapper;
    private final StringRedisTemplate redis;
    private final MarketingProperties properties;
    private final int batchSize;

    public ShortLinkBloomRecovery(RedissonClient redissonClient,
                                  LinkMapper linkMapper,
                                  StringRedisTemplate redis,
                                  MarketingProperties properties) {
        this(redissonClient, linkMapper, redis, properties, DEFAULT_BATCH_SIZE);
    }

    ShortLinkBloomRecovery(RedissonClient redissonClient,
                           LinkMapper linkMapper,
                           StringRedisTemplate redis,
                           MarketingProperties properties,
                           int batchSize) {
        this.redissonClient = redissonClient;
        this.linkMapper = linkMapper;
        this.redis = redis;
        this.properties = properties;
        this.batchSize = Math.max(1, batchSize);
    }

    @Override
    public void run(ApplicationArguments args) {
        RBloomFilter<String> bloom = redissonClient.getBloomFilter(ShortLinkRedisKeys.BLOOM_URI);
        if (bloom.isExists()) {
            // 布隆过滤器已存在，跳过全量重灌，仅确保就绪标记有效
            redis.opsForValue().set(ShortLinkRedisKeys.BLOOM_READY, "ready");
            log.info("短链布隆过滤器已存在，跳过启动全量恢复");
            return;
        }
        MarketingProperties.Shortlink shortlink = properties.getShortlink();
        bloom.tryInit(shortlink.getBloomExpectedInsertions(), shortlink.getBloomFalseProbability());
        long lastId = 0L;
        long restored = 0L;
        while (true) {
            List<Link> batch = linkMapper.selectList(Wrappers.<Link>lambdaQuery()
                    .select(Link::getId, Link::getFullShortUrl)
                    .eq(Link::getDelTime, 0L)
                    .gt(Link::getId, lastId)
                    .orderByAsc(Link::getId)
                    .last("LIMIT " + batchSize));
            if (batch == null || batch.isEmpty()) {
                break;
            }
            for (Link link : batch) {
                if (link.getId() != null && link.getId() > lastId) {
                    lastId = link.getId();
                }
                if (link.getFullShortUrl() != null && !link.getFullShortUrl().isBlank()) {
                    bloom.add(link.getFullShortUrl());
                    restored++;
                }
            }
            if (batch.size() < batchSize) {
                break;
            }
        }
        redis.opsForValue().set(ShortLinkRedisKeys.BLOOM_READY, "ready");
        log.info("短链布隆过滤器分页恢复完成，共加载 {} 条有效短链", restored);
    }
}
