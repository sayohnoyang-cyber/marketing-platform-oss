# 活动投放、主链与发布检查

本文档记录活动库存投放池、双层数量守恒、双重限领、直达页与短链解耦，以及发布前服务端阻断检查的设计约定，已与当前代码（`offer_*` 领域表、`offer:*` Redis 键族与 Flyway `V001`–`V019`）保持一致。

## 核心模型设计

| 主题 | 设计方案 |
| --- | --- |
| 券与活动关联 | 券模块维护 `offer_plan`（权益方案）与 `offer_inventory`（活动投放池）；活动表 `campaign_offer` 关联 `plan_id` 与 `inventory_id`，通过接口完成分配、追加、回收与领取 |
| 双层库存隔离 | `offer_plan.inventory_qty` 为方案未分配库存，`offer_plan.issued_total` 为发行总量；活动投放池 `offer_inventory.quantity` 从 `inventory_qty` 划出，彼此独立隔离 |
| 双重限领 | Redis 键统一以 `{planId}` 作为 Cluster Hash Tag：本场投放限领键 `offer:plan:{planId}:inventory:{inventoryId}:quota:{userId}`，方案总限领键 `offer:plan:{planId}:quota:{userId}`；同一 Lua 脚本原子检查两个上限，全部通过才发券 |
| 幂等与预扣票据 | `claim_ticket` 唯一键为 `(user_id, plan_id, inventory_id, request_id)`（直接领取时 `inventory_id = 0`）；Redis 预扣票据键为 `offer:plan:{planId}:inventory:{inventoryId}:ticket:{claimKey}`（直接领取为 `offer:plan:{planId}:ticket:{claimTicketId}`） |
| 活动主链与渠道 | 一场活动最多一条主链（`campaign_activity.main_link_id`），各渠道共用主链短码并携带 `?c={channel_code}`；普通短链管理接口禁止修改或回收活动主链 |
| 直接访问 | 活动直达页 `/a/{activityId}` 默认可用，不带渠道参数或无主链均可访问，空渠道归入「直接访问」 |
| 发布前检查 | `GET /api/merchant/activities/{id}/checks` 返回逐项校验结果，`POST .../publish` 在服务端复用同一套规则强校验，不信任前端状态 |
| 预算校验 | 按 `投放数量 × 单张最高优惠` 计算最大让利，核销规则必须包含 `capAmount`，无封顶金额的折扣券不允许发布 |

## 数量守恒

```text
offer_plan.issued_total = 未分配 offer_plan.inventory_qty + Σ 投放 offer_inventory.quantity + 直接领取张数
```

- 创建方案和追加发行量时，`inventory_qty` 与 `issued_total` 同步增加。
- 分配、追加活动投放从 `inventory_qty` 划入 `offer_inventory.quantity`，不改变 `issued_total`。
- 开场前允许减少投放，减少部分退回 `inventory_qty`，条件更新确保减完后不少于 `claimed_count`。
- 活动领取只增加该投放池的 `claimed_count`（并扣减 `offer:plan:{planId}:inventory:{inventoryId}`），不扣减 `offer_plan.inventory_qty`。
- 方案直接领取只扣减未分配的 `inventory_qty`（及 `offer:plan:{planId}:inventory`）。
- 活动终止或自然结束后，未领完的库存退回 `inventory_qty`，投放 `quantity` 收敛为 `claimed_count` 并冻结；用户已领到的券继续按原核销规则使用。

分配、追加、回收均基于 `offer_plan.inventory_qty` 与 `offer_inventory.quantity` 的条件更新执行。`offer_inventory_command` 按 `(inventory_id, idempotency_key)` 保证幂等：同键同参重复提交返回原结果，参数不一致返回冲突。

## 限领与序号分配

本场限领由 `offer_inventory.max_claims_per_user` 控制，仅统计该 `inventory_id` 下的领取；方案总限领统计该 `plan_id` 下直接领取与所有活动投放池的累计领取。本场限领不能高于方案总限领。

用户券在落库事务内通过 `FOR UPDATE` 递增分配方案维度 `claim_seq`，并同步记录 `claim_ticket.alloc_receive_count`（投放维度领取序号），避免高并发场景下 Redis 限领计数乱序回补触发 `(user_id, plan_id, claim_seq)` 唯一键冲突。

## 开场前后库存约束

- **开场前**：允许设置投放数量、减少未领数量、修改本场限领 `max_claims_per_user`，在尚未产生领取前允许更换绑定券。
- **开场后（含暂停状态）**：仅允许追加投放，禁止减少投放与修改限领；售罄后追加且活动仍在进行中时，入口恢复可领状态。
- **结束或终止**：冻结投放并由定时任务回收未领数量，不再允许领取。

当前一场活动绑定一张优惠券方案。

## 主链、直达页和渠道

活动发布后，直达落地页 `{publicBase}/a/{activityId}` 默认可用，不再强依赖推广主短链。需要短信、海报或分渠道推广时，可在工作台「推广入口（`promote`）」按需生成主链（短链模块以幂等键 `act:{activityId}:main` 创建），渠道推广地址为同一短码拼接 `c={channelCode}`。跳转响应 302 与 `Cache-Control: no-store`，访问统计经有界队列异步批量写入 Outbox，避免阻塞重定向。

主链停用时仅关闭短链与渠道短链跳转，直达落地页仍可正常访问与领券；普通短链管理接口禁止修改或回收活动主短链。单个渠道停用只影响该渠道，普通短链不走活动解析。

公开入口依据发布状态、渠道开关、服务端时间和投放剩余返回 `RESERVE`、`CLAIM`、`SOLD_OUT`、`ENDED` 或 `UNAVAILABLE`。预约与领取只认服务端签发的访问凭证，不接受客户端自报渠道。

## 发布检查

每项检查结果包含 `code`、`passed`、`reason`、`fix`（指向当前 4 视图工作台路由，如 `setup`、`promote`、`guard`，并兼容历史步骤跳转）。发布失败时返回未通过的阻断项，不修改活动状态。

- **阻断项**：活动时间窗口、券归属与有效期、投放数量与限领约束、最大让利不超过活动预算。
- **非阻断提示项**：推广主短链与渠道配置、预约预测状态（未生成短链、未建渠道或暂无预约均可发布）。

## 数据库迁移演进（Flyway `V001`–`V019`）

数据库 Schema 统一由 Flyway 管理（`marketing-app/src/main/resources/db`），与投放及主链相关的关键版本包括：

- `V005__allocation_main_link.sql`：引入发行总量、投放库存池、库存命令幂等表、`claim_ticket` 投放维度字段（`inventory_id`、`alloc_receive_count`）及活动主链/渠道可空字段。
- `V012`–`V014`：将权益/发券域表与字段统一收敛为 `offer_plan`（`inventory_qty`、`issued_total`）、`offer_inventory`（`max_claims_per_user`）、`claim_ticket`、`issued_voucher`、`voucher_redemption` 与 `campaign_offer`。
- `V017__scope_inventory_to_activity.sql`：为 `campaign_offer(inventory_id)` 建立唯一约束，并将 `offer_inventory` 的幂等作用域归入 `activity_id`（独立投放为 `0`）。
- `V018`–`V019`：补充用户会话版本 `iam_user.session_version` 与核心业务表二级索引，优化高并发读写与报表查询。

若存量老库跨版本升级至 `V017` 及以上，升级前可执行以下检查确认不存在多场活动共用同一库存池的历史数据：

```sql
SELECT inventory_id, GROUP_CONCAT(activity_id ORDER BY activity_id) AS activity_ids
FROM campaign_offer
WHERE inventory_id IS NOT NULL
GROUP BY inventory_id
HAVING COUNT(*) > 1;
```

若查询返回结果，需按历史发券记录与剩余预算人工核实归属后再执行迁移。
