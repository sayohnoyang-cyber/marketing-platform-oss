package com.sayohno.marketing.shortlink.bloom;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.shortlink.dao.entity.Link;
import com.sayohno.marketing.shortlink.dao.mapper.LinkMapper;
import com.sayohno.marketing.shortlink.redis.ShortLinkRedisKeys;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ShortLinkBloomRecoveryTest {

    @BeforeAll
    static void initMybatisLambdaCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Link.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void skipsFullScanWhenBloomAlreadyInitialized() {
        RedissonClient redisson = mock(RedissonClient.class);
        RBloomFilter<String> bloom = mock(RBloomFilter.class);
        LinkMapper linkMapper = mock(LinkMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);

        when(redisson.<String>getBloomFilter(ShortLinkRedisKeys.BLOOM_URI)).thenReturn(bloom);
        when(bloom.isExists()).thenReturn(true);
        when(redis.opsForValue()).thenReturn(ops);

        ShortLinkBloomRecovery recovery = new ShortLinkBloomRecovery(
                redisson, linkMapper, redis, new MarketingProperties(), 2);
        recovery.run(null);

        verify(linkMapper, never()).selectList(any());
        verify(bloom, never()).tryInit(any(Long.class), any(Double.class));
        verify(ops).set(ShortLinkRedisKeys.BLOOM_READY, "ready");
    }

    @Test
    @SuppressWarnings("unchecked")
    void restoresInCursorBatchesWhenBloomNotInitialized() {
        RedissonClient redisson = mock(RedissonClient.class);
        RBloomFilter<String> bloom = mock(RBloomFilter.class);
        LinkMapper linkMapper = mock(LinkMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);

        when(redisson.<String>getBloomFilter(ShortLinkRedisKeys.BLOOM_URI)).thenReturn(bloom);
        when(bloom.isExists()).thenReturn(false);
        when(redis.opsForValue()).thenReturn(ops);

        Link l1 = link(1L, "go.example/s/a1");
        Link l2 = link(2L, "go.example/s/a2");
        Link l3 = link(3L, "go.example/s/a3");
        when(linkMapper.selectList(any()))
                .thenReturn(List.of(l1, l2))
                .thenReturn(List.of(l3));

        ShortLinkBloomRecovery recovery = new ShortLinkBloomRecovery(
                redisson, linkMapper, redis, new MarketingProperties(), 2);
        recovery.run(null);

        verify(bloom).tryInit(100_000_000L, 0.001D);
        verify(linkMapper, times(2)).selectList(any());
        verify(bloom).add("go.example/s/a1");
        verify(bloom).add("go.example/s/a2");
        verify(bloom).add("go.example/s/a3");
        verify(ops).set(ShortLinkRedisKeys.BLOOM_READY, "ready");
    }

    private static Link link(long id, String full) {
        Link link = new Link();
        link.setId(id);
        link.setFullShortUrl(full);
        return link;
    }
}
