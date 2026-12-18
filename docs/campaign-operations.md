# 活动统计、预测、限流与预热

本文档说明 4 视图活动工作台中「实时与复盘（`analytics`）」和「高级保障（`guard`）」对应的访问统计、历史到场率校准、容量基线、预测限流、6 项分级预热、退款金额统计与消息观测机制。

## 数据库迁移与运行配置

数据库 Schema 由 Flyway 自动按序执行至当前版本 `V019`（含 `V006` 活动运营表、`V009` 退款金额与到场统计、`V012`–`V014` `offer_*` 领域表收敛、`V017` 库存按活动隔离、`V018` 会话版本与 `V019` 核心表二级索引）。

- 本地与测试环境默认开启 `FLYWAY_ENABLED=true`，应用启动自动迁移；生产环境由 `deploy/remote-deploy.sh` 在发布前备份数据库并按序执行增量 SQL（运行时注入 `SPRING_FLYWAY_ENABLED=false`）。
- `campaign_operation` 保存预测快照、预热执行与限流策略，按商家和活动隔离。
- `(activity_id, kind, request_key)` 唯一；相同请求重试复用记录，变更参数或活动配置须使用新 `requestKey`。
- 预热执行令牌防止接管后旧执行者覆盖结果；`RUNNING` 超过 30 秒无心跳时，同一请求可接管并重新执行安全任务。
- 配置指纹包含活动版本、状态、时间、预算、主链、券规则、投放数量与限领，以及渠道标识和开关；不包含已领量和访问量，领取本身不会使准备结果过期。
- 修改配置后旧快照和预热记录返回 `stale=true`。限流策略过期或与配置不符时自动回落至默认保护额度，运营可重新应用或明确停用。
- `marketing.capacity.deployment-id` 默认 `local-single`。硬件、实例数或资源规格变化时应更换该标识，旧容量基线自动失效。

## 访问统计

公开跳转和活动入口统一使用服务端签发的 `marketing_visitor` HttpOnly Cookie。客户端传入的 `visitorId` 或 `X-Visitor-Id` 不作为统计身份。系统过滤常见 bot/spider/crawler/slurp User-Agent（基础爬虫过滤，不替代完整风控系统）。

活动有效访问是合法活动入口产生的访问记录，按浏览器访客去重。停用渠道、未知来源和常见爬虫不计数。活动总数在活动范围去重，各来源在来源范围去重；同一浏览器先后访问两个渠道时，全场记 1 人、各渠道各记 1 人，不能将渠道 UV 直接相加作为全场 UV。旧的 `landing`、`anonymous` 常量身份不纳入有效访客数。

短链统计来自 Outbox 访问事件与访问明细，按短链去重后汇总为「全部短链有效访问」。异步投递可能存在短暂延迟，且与活动落地页到达属于不同观测点。预热与后台沙箱预览不会触发公开跳转或写入访问统计。

- `GET /api/merchant/links/stats`：当前商家所有未回收短链的 PV/UV 与口径说明。
- 活动列表、详情、`report`、`dashboard`、`review` 均返回真实 `visits`。
- 来源明细中的预约、领取、核销和退款计数来自真实业务记录。
- 当前为累计统计，Cookie 被禁用或清除会影响访客去重。

## 预测快照与容量基线

- `GET/POST /api/merchant/activities/{id}/forecasts`：读取最近 20 次快照或保存服务端计算结果。
- 保存参数：`requestKey`、按渠道 ID/`direct` 索引的 `arrivalRates`、`growthPercent`、`attempts`、`scenario`、`unreservedQps`、可选 `baselineId`。
- 预约人数由服务端查询，不能由客户端伪造。停用渠道不计入预计到场；未预约流量通过额外 QPS 显式输入。系统同时统计活动有效访客数 `totalVisits`、访问→预约转化率与未预约访客参考 QPS；尚无预约但已有有效访问量时，开场计划会将参考 QPS 纳入容量风险评估。
- 10 秒开场窗口公式：`Σ(来源预约 × 到场率) × (1 + 增长率) × 人均尝试 / 10`。
- 三场景（稳健 / 标准 / 极端）分别乘以 `1.0 / 1.8 / 2.8` 并叠加未预约 QPS。系数和到场率属于运营假设，库存不截断预计需求。
- 快照固定当时的预约数、参数、配置指纹、模型版本、生成时间和容量基线引用，支持历史参数恢复与 JSON 报告导出。

`GET/POST /api/merchant/capacity-baselines` 用于录入可追溯的领券接口压测报告（当前商家可选最近 50 项）。录入校验要求：压测时长不少于 30 秒且样本数不少于 1000、P99 不超过 1000ms、错误率不超过 1%、样本数与稳定吞吐基本匹配、测量时间不在未来、有效期不超过测量后 7 天。安全容量按 `max(1, floor(实测QPS × 0.8))` 计算。

## 动态限流

- `PUT /api/merchant/activities/{id}/rate-limit-policy`（参数 `requestKey`、`forecastId`）应用策略；`GET` 读回当前策略；`DELETE` 明确停用。
- 仅允许基于当前配置下已保存且关联有效容量基线的预测生成策略；Redis 不可用时拒绝应用。
- 总额度取场景需求与安全容量中的较小值；渠道按预计到场占比分配，未知/零占比来源保留最小额度。
- 真实领券在校验访问凭证后立即执行限流，早于活动/渠道/投放查库和领取意向落库；使用单次 Redis Lua 滑动窗口脚本原子检查单用户频控（`marketing.capacity.per-user-claim-qps`，默认每秒 2 次）、活动总额与来源额度。单用户超限时优先拒绝且不消耗活动与渠道配额；窗口基于 Redis 服务端时间，切换渠道无法绕过活动总额。
- 无生效策略或策略失效时，回落到默认保护额度 `marketing.capacity.default-claim-qps`（默认每场每秒 200，0 表示关闭）。
- 策略在本机缓存 `marketing.capacity.policy-cache-ttl`（默认 3 秒），应用或停用时立即发布 `campaign:ratelimit:invalidate` 通知刷新。
- 超限返回 HTTP 429，错误码 `A000008`。限流先于幂等查询，已成功的请求在超额重试时也可能收到 429，稍后重试仍返回原券，不会重复发券。

## 6 项分级预热

- `POST /api/merchant/activities/{id}/prepare-runs`（参数 `requestKey`）；`GET .../prepare-runs` 读取最近 20 次；`GET .../prepare-runs/{runId}` 读取单次执行明细。
- 兼容保留 `preparation-runs` 路径别名。

6 项任务逐项持久化开始时间、结束时间、状态与说明：

1. 活动/券关系与发布条件校验。
2. 短链跳转缓存（`shortlink:goto:*`）与布隆过滤器（`shortlink:bloom:uri`）读回，不生成访问事件，不强制重建未恢复的布隆。
3. 券公开展示规则缓存（`coupon:offer:{planId}`）写入与读回，不与库存键混用。
4. 投放库存缓存（`offer:plan:{planId}:inventory:{inventoryId}`）预热与核对：键尚未初始化时使用 `SET NX` 写入扣除在途 `RESERVED` 票据后的可用剩余并读回验证（发布活动时也会静默预热）；键已存在时只读比对，发现可能的在途预扣记 `UNVERIFIED`，不覆盖运行中库存。
5. 当前活动版本的展示读缓存（`campaign:page:{activityId}`）准备与读回；公开页面仍以数据库动态状态为权威。
6. 关联容量报告并检查可用性，结合有效访问量、预测峰值与安全容量输出分级预热强度（`STANDARD` / `ELEVATED` / `PEAK_PROTECT`）和保护建议（开启限流或切换异步领券）；缺少消费吞吐/积压排空实测时标记 `UNVERIFIED`，不伪报成功。

执行结果支持 `SUCCEEDED`、`PARTIAL`、`FAILED`、`STALE`（单项另有 `SKIPPED`、`UNVERIFIED`），支持幂等与安全重试。预热本身不改变基础设施规模、库存总量或发布状态。

## 名称与自定义标识

- 普通短链支持 `name` 与可选 `shortUri`（2–12 位字母或数字，留空自动生成 6 位随机码）；冲突返回 409，不覆盖已有链接。
- 活动渠道支持可选 `channelCode`（2–12 位字母或数字，活动内唯一，留空由系统生成）。

## 归因事件隔离

核销和退款输入事件使用 `redeem:{settlementId}` / `refund:{settlementId}`；派生输出使用 `campaign:redeem:{settlementId}` 等独立命名空间，避免全局 Outbox 唯一键冲突。派生事件通过 `campaign-report` Inbox 做幂等投递审计，报表投影在转换事务中原子写入。

## 历史到场率校准

`GET /api/merchant/activities/{id}/forecast-calibration` 读取当前工作空间最近 90 天、最多 20 场同类型已发布活动（排除当前活动、未经过完整开场 10 秒窗口的活动及其他工作空间/类型）。

- 分母为开场前有效预约人数；分子为开场 10 秒内存在合法活动访问或成功领取的人数（按用户去重，跨渠道回访归入原预约来源）。
- 优先按渠道名称匹配历史，直接访问单独匹配；样本不足 20 人时回退至同类型工作空间汇总；仍不足则默认 40%（`source=DEFAULT`、`usable=false`）。
- 新预测自动采纳可用历史到场率，已有快照不自动覆盖；快照保存 `historyReference` 供复盘与导出追溯。

## 退款金额统计

`voucher_redemption` 记录 `order_amount`、`refund_amount` 与 `refunded_at`。锁券时记录真实传入的订单金额，同订单重试不可篡改。`POST /api/user/vouchers/{id}/refund` 支持可选 `refundAmount`，按整单退券语义校验等于 `订单金额 - 优惠金额`（支持 0 实付整单退券，不支持部分退款或多次退款）。

旧调用省略金额仍保持兼容并记为待补录；具备订单金额的新结算可在退款后用同一接口补录一次金额（不重复退券、不新增转化事件）。活动与来源报表返回 `knownRefundAmount`、`unreportedRefunds`、`refundAmountStatus` 与 `refundAmount`（全部金额齐全时返回合计，无退款为 `0`；存在缺失笔数时 `refundAmount` 为 `null` 并展示已知金额与待补录笔数）。`GET /api/user/vouchers/{id}/redemptions` 允许券所属用户查询最近 50 笔结算。

## 消息观测

`GET /api/merchant/activities/{id}/message-status` 返回本场活动相关的 Outbox 待发、发送中、已发待回执、重试、死信、超时发送及近 5 分钟处理量，覆盖领券、核销、退款、转化投递与主链访问统计事件。核销/退款要求具备 `coupon-event` 与 `campaign-conversion` 双回执，转化投递要求具备 `campaign-report` 回执。

按完整回执事件去重计数，输出 `observedPerSecond`、`estimatedDrainSeconds`、`oldestPendingSeconds`；近 5 分钟平均处理速率不代表系统最大容量上限，`capacityVerified=false` 保持显式提示。工作台「实时与复盘」及「高级保障」在页面可见时每 10 秒刷新消息状态，页面隐藏时暂停刷新。

## 预约驱动的开场评估

`GET /api/merchant/activities/{id}/opening-plan` 返回当前预约驱动的开场评估（不写入快照），与保存预测共用计算口径。新增预约会触发 `reservationsChanged` 与 `forecastNeedsRefresh`，配置变更或容量基线失效也会提示刷新预测。

- `reservationCount` / `eligibleReservations`：总有效预约与当前启用入口对应的有效预约。
- `expectedArrivals` / `peakQps`：开场 10 秒内预计到场人数与所选场景领券请求峰值估计。
- `capacityStatus`：`NO_SAMPLE`、`NO_ACTIVE_ENTRY`、`UNVERIFIED`、`OVER_CAPACITY`、`WITHIN_CAPACITY`。
- `nextAction`：结合活动阶段与准备状态动态引导下一步动作。

## 自动化验证范围

- **前端模型测试**（`npm --prefix console-vue run test:models`）：校验前端限领、阻断、预测增长/权重、折扣语义、公开链接拼接与停用来源逻辑。
- **后端单元测试**（`./mvnw test`）：覆盖统计去重、爬虫排除、快照幂等与失效、商家隔离、预热接管令牌、自定义标识与退款归因等业务规则。
- **真实依赖集成测试**（`MARKETING_IT=true`）：`RealRedisMysqlIT`、`AllocationRedisMysqlIT` 与 `CampaignRedisOperationsIT` 验证真实 MySQL 8 + Redis 7 下的双层库存防超发、Lua 预扣回补、策略应用与跨来源活动总限流。
