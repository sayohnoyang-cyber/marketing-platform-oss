package com.sayohno.marketing.web;

import com.sayohno.marketing.common.config.MarketingProperties;
import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.common.result.RequestIds;
import com.sayohno.marketing.common.result.Result;
import com.sayohno.marketing.common.result.Results;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 真实就绪健康检查接口：实际探测数据库与（启用时的）Redis 连接可用性。
 * 任一必需依赖异常时返回 HTTP 503 与组件状态明细，供负载均衡与发布脚本识别故障实例。
 */
@RestController
public class HealthController {
    private static final Logger log = LoggerFactory.getLogger(HealthController.class);
    private static final int DB_QUERY_TIMEOUT_SECONDS = 2;

    private final DataSource dataSource;
    private final ObjectProvider<RedisConnectionFactory> redisConnectionFactoryProvider;
    private final MarketingProperties properties;

    public HealthController(DataSource dataSource,
                            ObjectProvider<RedisConnectionFactory> redisConnectionFactoryProvider,
                            MarketingProperties properties) {
        this.dataSource = dataSource;
        this.redisConnectionFactoryProvider = redisConnectionFactoryProvider;
        this.properties = properties;
    }

    @GetMapping("/api/health")
    public ResponseEntity<Result<Map<String, Object>>> health() {
        Map<String, Object> components = new LinkedHashMap<>();
        boolean dbUp = probeDatabase(components);
        boolean redisHealthy = probeRedis(components);

        boolean healthy = dbUp && redisHealthy;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", healthy ? "UP" : "DOWN");
        payload.put("components", components);

        if (healthy) {
            return ResponseEntity.ok(Results.success(payload));
        }

        // 依赖不可用时返回 503，同时保留组件明细便于排障
        Result<Map<String, Object>> failure = new Result<>();
        failure.setCode(ErrorCode.SYSTEM.code());
        failure.setMessage("依赖组件健康检查未通过");
        failure.setData(payload);
        failure.setRequestId(MDC.get(RequestIds.MDC_KEY));
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(failure);
    }

    private boolean probeDatabase(Map<String, Object> components) {
        Map<String, Object> detail = new LinkedHashMap<>();
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(DB_QUERY_TIMEOUT_SECONDS);
            // 轻量探活 SQL，兼容 MySQL 与 H2 测试环境
            statement.execute("SELECT 1");
            detail.put("status", "UP");
            components.put("db", detail);
            return true;
        } catch (Exception exception) {
            log.warn("健康检查数据库探测失败: {}", exception.getMessage());
            detail.put("status", "DOWN");
            detail.put("error", briefError(exception));
            components.put("db", detail);
            return false;
        }
    }

    private boolean probeRedis(Map<String, Object> components) {
        Map<String, Object> detail = new LinkedHashMap<>();
        // 关闭 Redis（如 H2 单测环境）时跳过连接探测，不影响整体就绪状态
        if (!properties.getRedis().isEnabled()) {
            detail.put("status", "DISABLED");
            components.put("redis", detail);
            return true;
        }
        RedisConnectionFactory factory = redisConnectionFactoryProvider.getIfAvailable();
        if (factory == null) {
            log.warn("健康检查发现 Redis 已启用但未注入 RedisConnectionFactory");
            detail.put("status", "DOWN");
            detail.put("error", "RedisConnectionFactory 未注入");
            components.put("redis", detail);
            return false;
        }
        try (RedisConnection connection = factory.getConnection()) {
            String pong = connection.ping();
            if (pong != null && "PONG".equalsIgnoreCase(pong.trim())) {
                detail.put("status", "UP");
                components.put("redis", detail);
                return true;
            }
            detail.put("status", "DOWN");
            detail.put("error", "PING 响应异常: " + pong);
            components.put("redis", detail);
            return false;
        } catch (Exception exception) {
            log.warn("健康检查 Redis 探测失败: {}", exception.getMessage());
            detail.put("status", "DOWN");
            detail.put("error", briefError(exception));
            components.put("redis", detail);
            return false;
        }
    }

    private static String briefError(Exception exception) {
        String message = exception.getMessage();
        if (message == null || message.isBlank()) {
            return exception.getClass().getSimpleName();
        }
        return message.length() > 160 ? message.substring(0, 160) : message;
    }
}
