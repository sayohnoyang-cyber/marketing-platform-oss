package com.sayohno.marketing.campaign.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sayohno.marketing.campaign.dao.entity.CampaignActivity;
import com.sayohno.marketing.common.redis.RedisKeyPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 活动页展示数据缓存，遵循标准 Cache-Aside 模式：
 * 先查 Redis，命中直接返回；未命中再构建/查询并回填 Redis；活动变更时主动失效。
 */
@Service
public class CampaignPageCache {
    private static final Logger log = LoggerFactory.getLogger(CampaignPageCache.class);
    private static final Duration CACHE_TTL = Duration.ofMinutes(5);
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final ObjectProvider<StringRedisTemplate> redis;
    private final ObjectMapper json;

    public CampaignPageCache(ObjectProvider<StringRedisTemplate> redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    public Map<String, Object> view(CampaignActivity activity) {
        return view(activity.getId(), activity.getVersion(), () -> buildView(activity));
    }

    /**
     * 标准 Cache-Aside 读取入口：先读 Redis，命中则跳过 loader 直接返回，miss 时再回填缓存。
     */
    public Map<String, Object> view(long activityId, Integer version, Supplier<Map<String, Object>> loader) {
        String cacheKey = key(activityId, version);
        StringRedisTemplate cache = redis.getIfAvailable();
        if (cache != null) {
            try {
                String cached = cache.opsForValue().get(cacheKey);
                if (cached != null && !cached.isBlank()) {
                    return json.readValue(cached, MAP_TYPE);
                }
            } catch (Exception exception) {
                log.warn("读取活动展示缓存失败，将回源构建 key={}", cacheKey, exception);
            }
        }
        Map<String, Object> data = loader.get();
        if (cache != null && data != null) {
            try {
                cache.opsForValue().set(cacheKey, json.writeValueAsString(data), CACHE_TTL);
            } catch (Exception exception) {
                log.warn("回填活动展示缓存失败 key={}", cacheKey, exception);
            }
        }
        return data;
    }

    public void evict(long activityId, Integer version) {
        if (version == null) {
            return;
        }
        StringRedisTemplate cache = redis.getIfAvailable();
        if (cache == null) {
            return;
        }
        String cacheKey = key(activityId, version);
        try {
            cache.delete(cacheKey);
        } catch (Exception exception) {
            log.warn("清理活动展示缓存失败 key={}", cacheKey, exception);
        }
    }

    public Map<String, Object> warm(CampaignActivity activity) {
        StringRedisTemplate cache = redis.getIfAvailable();
        if (cache == null) {
            return Map.of("status", "UNVERIFIED", "detail", "Redis未启用，无法准备活动读缓存");
        }
        String cacheKey = key(activity.getId(), activity.getVersion());
        Map<String, Object> data = buildView(activity);
        try {
            String text = json.writeValueAsString(data);
            cache.opsForValue().set(cacheKey, text, CACHE_TTL);
            boolean matched = text.equals(cache.opsForValue().get(cacheKey));
            return Map.of("status", matched ? "SUCCEEDED" : "FAILED",
                    "detail", matched ? "本场活动版本的展示数据已写入并读回" : "活动读缓存不一致");
        } catch (Exception exception) {
            log.warn("预热活动展示缓存失败 key={}", cacheKey, exception);
            return Map.of("status", "FAILED", "detail", "活动读缓存无法验证");
        }
    }

    private Map<String, Object> buildView(CampaignActivity activity) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("activityId", activity.getId());
        data.put("name", activity.getName());
        data.put("startTime", activity.getStartTime().toString());
        data.put("endTime", activity.getEndTime().toString());
        return data;
    }

    private String key(long activityId, Integer version) {
        return RedisKeyPolicy.require("campaign:page:" + activityId + ":" + version);
    }
}
