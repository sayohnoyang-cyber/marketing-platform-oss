package com.sayohno.marketing.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Data
@ConfigurationProperties(prefix = "marketing")
public class MarketingProperties {
    private final Redis redis = new Redis();
    private final Session session = new Session();
    private final Mq mq = new Mq();
    private final Web web = new Web();
    private final Shortlink shortlink = new Shortlink();
    private final Outbox outbox = new Outbox();
    private final Offer offer = new Offer();
    private final Capacity capacity = new Capacity();
    private final Campaign campaign = new Campaign();

    @Data
    public static class Capacity {
        /** Change whenever instance count, hardware or limits change. */
        private String deploymentId = "local-single";
        /** 没有有效限流策略时每场活动领券的默认每秒额度，0 表示不启用默认保护。 */
        private int defaultClaimQps = 200;
        /** 单用户每秒允许的最大领券请求次数，0 表示关闭单用户频控。 */
        private int perUserClaimQps = 2;
        /** 限流判定在本机的缓存时长，策略应用或停用时立即失效。 */
        private Duration policyCacheTtl = Duration.ofSeconds(3);
        /** 预测中未预约有效访客转化为开场 10 秒到场的参考系数。 */
        private double unreservedArrivalRate = 0.2D;
        /** 是否开启开场前 5 分钟自动预热调度兜底。 */
        private boolean autoPrepareEnabled = false;
    }

    @Data
    public static class Redis {
        private boolean enabled = true;
    }

    @Data
    public static class Session {
        private Duration ttl = Duration.ofMinutes(30);
        /** 单个登录会话允许滑动续期的最长总时限，防止脚本轮询导致会话无限期有效。 */
        private Duration maxLifetime = Duration.ofHours(12);
        /** 用户上下文在本机的短缓存时长，默认 0 表示每次实时校验账号与成员状态；大促高峰可按需设为数秒。 */
        private Duration contextCacheTtl = Duration.ZERO;
        /** 用户安全态与工作空间状态的本机 L1 缓存时长，默认 0 保持单测实时查库语义，生产建议 15s。 */
        private Duration authStateCacheTtl = Duration.ZERO;
        /** Redis 会话滑动续期最小间隔，避免高频轮询重复触发 EXPIRE。 */
        private Duration touchInterval = Duration.ofMinutes(1);
    }

    @Data
    public static class Mq {
        private boolean enabled = false;
        private String nameServer = "127.0.0.1:9876";
        private String topic = "marketing-event";
        /**
         * 是否订阅 RocketMQ 死信队列（%DLQ%*）；RocketMQ 默认将自动生成的死信主题权限设为只写（perm=2），
         * 需在运维侧显式开启读权限后才可启用订阅，因此默认关闭以免启动订阅失败。
         */
        private boolean dlqSubscribeEnabled = false;
        /** RocketMQ 推模式消费者最小工作线程数。 */
        private int consumeThreadMin = 16;
        /** RocketMQ 推模式消费者最大工作线程数。 */
        private int consumeThreadMax = 32;
    }

    @Data
    public static class Web {
        private List<String> corsAllowedOrigins = new ArrayList<>(List.of(
                "http://127.0.0.1:5173",
                "http://localhost:5173",
                "http://127.0.0.1:5174",
                "http://localhost:5174"
        ));
        private String consoleBaseUrl = "http://127.0.0.1:5173";
    }

    @Data
    public static class Shortlink {
        /** 布隆过滤器默认预期容量（100 万，兼顾常见中小规模部署的 Redis 内存占用）。 */
        private long bloomExpectedInsertions = 1_000_000L;
        private double bloomFalseProbability = 0.001D;
        private String publicBaseUrl = "http://127.0.0.1:9100";
        private boolean trustForwarded = false;
        /** 302 跳转是否异步入队批量写入访问统计，避免高并发跳转热路径同步阻塞写库。 */
        private boolean asyncVisitRecord = true;
    }

    @Data
    public static class Outbox {
        private boolean publishEnabled = true;
        private int maxRetries = 8;
        private Duration retryDelay = Duration.ofSeconds(5);
        private Duration sendingLease = Duration.ofSeconds(30);
        private int batchSize = 200;
        private int maxPerCycle = 2000;
        private Duration retention = Duration.ofDays(7);
        private Duration visitRetention = Duration.ofDays(95);
        /** 本地模式 Outbox 分片并行派发并发度（按分片键保序、跨分片并行）。 */
        private int dispatchConcurrency = 8;
        /** 是否开启事务提交后事件驱动即时唤醒 OutboxPublisher，降低异步落库空等延迟。 */
        private boolean immediateWakeupEnabled = true;
        /** 是否为 CLAIM 类型转化额外发射 campaign.conversion 审计事件（默认关闭以削减秒杀写放大）。 */
        private boolean claimConversionAuditEnabled = false;
    }

    @Data
    public static class Offer {
        private boolean grantBatchScanEnabled = true;
        private Duration grantBatchLease = Duration.ofMinutes(2);
        private Duration grantBatchRowDelay = Duration.ZERO;
        /** 是否开启异常中断领券票据的定时恢复扫描（与批量发券扫描独立）。 */
        private boolean claimRecoveryEnabled = true;
        private Duration claimRecoverAfter = Duration.ofSeconds(15);
        /** Redis 预扣在途索引（K6 pending ZSet）的租约时长，超时后由 Sweeper 核对 DB 兜底。 */
        private Duration pendingHoldLease = Duration.ofSeconds(30);
        /** 是否开启 Redis 在途预扣防少卖清扫调度器（Sweeper）。 */
        private boolean sweeperEnabled = true;
        /** 是否开启锁券超时释放与过期券状态刷新定时任务。 */
        private boolean voucherLifecycleScanEnabled = true;
        /** 用户下单锁券（HELD）超过该时长未核销将自动释放回可用或过期态。 */
        private Duration holdTimeout = Duration.ofMinutes(15);
    }

    @Data
    public static class Campaign {
        /** HMAC-SHA256 访问凭证签名密钥（生产环境建议通过环境变量覆盖）。 */
        private String credentialSecret = "marketing-campaign-visit-hmac-secret-v1-change-in-prod";
        /** 是否开启落地页访问记录内存队列批量异步落库。 */
        private boolean asyncVisitRecord = true;
        /** 落地页访问异步缓冲队列最大容量。 */
        private int visitQueueCapacity = 10_000;
        /** 落地页访问单批刷盘最大条数。 */
        private int visitBatchSize = 200;
        /** 匿名 HMAC 凭证（userId=0）首次领券/预约时是否默认启用 Redis NX 单用户绑定。 */
        private boolean anonymousCredentialRedisBind = true;
    }
}
