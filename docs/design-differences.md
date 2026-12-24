# 架构设计与工程取舍

本文档记录 `marketing-platform` 在模块化单体架构、数据一致性、高并发领券与缓存治理上的核心工程取舍。

| 主题 | 常见问题 / 风险 | 平台设计方案 |
| --- | --- | --- |
| 启动与发现机制 | 拆分多个微服务并引入注册中心会显著提高本地与中小规模部署复杂度 | 采用 `MarketingApplication` 单一启动入口，仅扫描 `com.sayohno.marketing`，按 Maven 子模块划分领域边界，不依赖外部服务发现与网关 |
| Mapper 扫描 | 不限定注解扫描时容易把普通业务接口误注册为 MyBatis Mapper | `@MapperScan` 严格限定只扫描带有 `@Mapper` 注解的接口 |
| 聚合构建 | 在多模块 Maven Reactor 根路径直接执行 `spring-boot:run` 会因父 POM 无主类失败 | 父模块默认跳过 `spring-boot-maven-plugin`，仅在 `marketing-app` 模块执行 |
| 数据库迁移管理 | 手工维护 SQL 或通过 Compose 挂载初始化脚本容易在增量升级时漏跑或重复执行 | 使用 Flyway 统一管理 `classpath:db` 增量迁移脚本（当前截至 `V020`，涵盖领域表命名收敛、活动级库存隔离、会话版本控制、核心表二级索引与秒杀去热点锁/Outbox 索引优化）；本地 `docker-compose.yml` 仅负责拉起中间件，不挂载 SQL |
| 身份与鉴权 | 硬编码演示用户或信任客户端传入的 `merchantId`、`userId` 会造成越权风险；高频轮询下每请求查库与续期压力大 | 服务端会话仅保存认证用户编号，工作空间归属与成员权限由服务端核验；C 端热路径跳过商家上下文查询，通过 L1 Caffeine + L2 Redis + Pub/Sub 跨节点失效实现热路径 0 DB 鉴权与 `touchInterval` 续期节流；改密时原子递增 `iam_user.session_version` 并提交后广播撤销旧会话 |
| 密码安全 | 明文或弱哈希存储密码存在泄漏风险 | 统一使用 BCrypt 哈希存储；登录失败统一返回“用户名或密码错误”，账号停用状态单独校验 |
| 多端会话 | 单用户单 Token 哈希结构无法良好支持多设备独立续期与登出 | 会话键采用 `identity:session:{token}`，支持多端共存，登出仅销毁当前 Token，并支持高并发读场景下的短时本地缓存优化 |
| Redis 键空间与分槽 | 自定义全局前缀序列化器容易导致普通读写与 Lua 脚本、Pipeline 访问不同物理键；多键 Lua 在 Cluster 模式下易触发 `CROSSSLOT` | 不注册隐式前缀序列化器；各模块键名显式携带 `identity:`、`offer:`、`shortlink:`、`campaign:`（及券公开展示缓存 `coupon:offer:{planId}`）命名空间。优惠券库存、限领配额与领券票据键统一采用 `offer:plan:{planId}:*` Cluster Hash Tag，保证同方案多键 Lua 落在同一哈希槽 |
| 领券 Lua 过期单位 | 毫秒时间戳直接传入按秒解释的 `EXPIRE` 会导致限领计数键过期时间失真 | 领券与预扣 Lua 脚本统一约定过期时间参数以秒为单位 |
| 布隆过滤器恢复 | 布隆过滤器丢失或未就绪时若直接拦截未命中请求，会导致合法短链全部 404 | Redisson 布隆过滤器固定为 `shortlink:bloom:uri`；应用启动时从 `link` 表重建，完成后写入 `shortlink:bloom:uri:ready` 标记，重建完成前未命中请求继续回源查库 |
| 主键与表结构 | 早期过度分库分表会割裂跨维度查询与事务边界 | 采用标准单库表结构与雪花算法主键，通过复合唯一索引、二级索引（`V019`）与条件更新保障并发安全与查询性能 |
| 短链归属与唯一键 | 删除短链后需允许同一完整短链再次创建，同时保留回收站恢复能力 | 归属绑定 `merchant_id`；保留 `(full_short_url, del_time)` 唯一键，`del_time = 0` 表示有效记录，`del_flag` 作为普通字段显式过滤 |
| 领券幂等、防少卖与去热点锁 | 先写库再扣 Redis 会让 99% 售罄请求打爆 DB；活动级单行 `offer_inventory FOR UPDATE` 会将单场落库 TPS 锁死；先扣后写崩溃易产生少卖 | 预生成雪花 `tid` 先执行同槽 Lua 预扣（99% 售罄/超限 0 DB），仅抢中请求走 2 条 INSERT 短事务；同槽 `pending` ZSet + Sweeper Fencing Tombstone 闭合崩溃防少卖；异步落库改用 `offer_user_quota(user_id, plan_id)` 用户级点锁锚点（事务外 auto-commit 初始化）+ 事务末尾 `claimOne` 乐观条件扣库消除活动级全局行锁；查单复用同槽 K5 Hash + 5s 独立负缓存 + 前端退避轮询实现 0 DB 查单 |
| 活动访问凭证与人群资格 | 落地页与领券同步读写 `campaign_visit`、新客/会员资格实时 `COUNT(*)` 易成大促瓶颈 | 落地页签发自包含 HMAC-SHA256 无状态凭证（预生成雪花 `visitId`），有界队列每 200ms 批量落库（匿名凭证默认 Redis NX 单用户绑定，极端溢出由发券归因幂等补录）；新客/会员资格走 Redis Hash + 老客不可逆 L1 + 新客 120s `newlock` 防并发占位 |
| 结算与核销约束 | 缺少订单唯一约束容易在并发重试下产生重复结算行 | `voucher_redemption` 建立 `(order_no, voucher_id)` 唯一约束，记录 `order_amount`、`refund_amount` 与 `refunded_at`；锁定、核销、退款、取消均采用基于前置状态的条件更新 |
| 短链跳转入口 | 短链跳转与管理 API 同进程部署时，根路径通配会拦截 `/api` 路由 | 公开短链跳转统一使用 `GET /s/{shortUri}`，公开域名由 `SHORTLINK_PUBLIC_BASE_URL` 控制，默认忽略未授信转发头 |
| 可靠事件投递与瘦身 | 业务操作后裸发 MQ 易丢事件；多级级联 Outbox 与逐条抢占串行投递造成严重写放大与延迟 | 本地 `infra_outbox_event` 采用单 SQL `claimBatch` 批量抢占 + 按 `userId` 分片并发保序投递 + 事务后即时唤醒（RocketMQ 模式支持批量发送）；秒杀发券经 `VoucherLifecycleHook` SPI 3A 瘦身（3 级级联→1 级，异常降级补发 `coupon.claim`），大幅削减写放大与端到端延迟 |
| 批量发券调度 | 引入外部重型调度中心会增加额外运维组件负担 | 应用内基于数据库租约抢占扫描 `grant_batch`，单行执行使用 `b:{taskId}:{rowNo}` 幂等键防重 |
| Excel 组件依赖 | EasyExcel 4.0.1 内置 POI 依赖新版 `ZipArchiveEntry` 方法签名 | 显式声明 `commons-compress 1.26.2`，避免导出或解析时触发 `NoSuchMethodError` |
