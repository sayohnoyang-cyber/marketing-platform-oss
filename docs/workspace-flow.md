# 活动工作台路由与状态

本文档记录当前 4 视图活动工作台的前端路由结构、活动生命周期状态及核心统计口径。

## 页面与路由

前端路由定义于 `console-vue/src/router/index.js`，活动工作台收拢为 4 个核心视图，并保留旧版 7 步路由自动重定向：

| 路径 | 页面与说明 |
| --- | --- |
| `/overview` | 营销总览：按当前活动阶段引导进入配置、推广、实时与复盘或高级保障 |
| `/activities` | 活动列表：支持按状态筛选、复制与管理 |
| `/activities/new` | 创建活动 |
| `/activities/:activityId/setup` | **视图 1 · 活动配置**：合并基本信息与选券投放（兼容旧路由 `/info`、`/pick` 重定向） |
| `/activities/:activityId/promote` | **视图 2 · 推广入口**：活动直达链接默认可用，按需生成主短链与分渠道推广码（兼容 `/link`） |
| `/activities/:activityId/analytics` | **视图 3 · 实时与复盘**：合并开场实时看板与五级转化漏斗复盘（兼容 `/live`、`/review`） |
| `/activities/:activityId/guard` | **视图 4 · 高级保障**：收拢流量预测与动态限流、6 项开场预热及消息积压观测（兼容 `/forecast`、`/prepare`） |
| `/links` | 短链管理：统一查看活动主链与普通外部短链 |
| `/coupons` | 券库：管理权益方案（`offer_plan`）、追加发行量与启停 |
| `/coupon-management` | 商家核销台：查券、优惠试算、一步核销与整单退款 |
| `/preview` | 领券页沙箱预览，不写入真实访问统计 |
| `/account` | 账号与安全设置（修改密码会递增 `session_version` 并撤销旧会话） |
| `/my-coupons` | 用户端「我的券」：展示核销码、个人券包及订单退款记录（普通领券用户默认落地页） |
| `/a/:id` | 公开活动落地页（支持直接访问与 `?c=渠道码` 归因） |

当前活动以路由参数 `activityId` 为准，详情请求 `GET /api/merchant/activities/{id}`。

## 活动状态

发布状态存储在 `campaign_activity.status`：

| 值 | 名称 | 含义 |
| --- | --- | --- |
| `0` | `DRAFT` | 草稿 |
| `1` | `PUBLISHED` | 已发布 |
| `4` | `OFFLINE` | 下线：保留活动投放池，活动结束前可重新发布 |
| `5` | `PAUSED` | 暂停：临时暂停领取，允许追加投放 |
| `6` | `CANCELLED` | 终止：不可恢复，回收未领投放库存至 `offer_plan.inventory_qty` |

时间阶段由服务端根据当前时间与活动起止时间实时计算（开场前 / 领取中 / 已结束）。已发布且未到开场时间即自动处于预热阶段，无需额外配置预热时间；公开入口状态由发布状态、时间阶段与投放库存剩余共同推导。

下线操作不冻结库存；终止和自然结束后的库存回收由 `CampaignRecycleScheduler` 定时执行，公开访问接口不会顺带修改库存。

## 统计口径

- `claimed`：本场活动投放池（`offer_inventory.claimed_count`）已领取张数，用于计算剩余可领数量。
- `claims`：归因成功的领取记录合计（含直接访问）。
- 来源明细单独列出「直接访问」；未知或停用渠道参数拒绝进入，不归并到其他渠道。
- **退款金额统计**：`voucher_redemption` 已记录 `order_amount`、`refund_amount` 与 `refunded_at`（详见 `V009` 与 [campaign-operations.md](campaign-operations.md)）。活动与来源报表返回 `knownRefundAmount`、`unreportedRefunds`、`refundAmountStatus` 与 `refundAmount`：所有退款均已记录金额时 `refundAmount` 为合计金额（无退款时为 `0`）；仅当存在未录入金额的历史退款或省略金额待补录记录时，`refundAmount` 返回 `null`，界面明确展示已知退款金额与待补录笔数。
- 核销率分子为当前已核销且未退款的去重券数，分母为本场已领张数（严格不超过 100%）。
- 短链管理列表区分「短链点击」（302 跳转去重）与「落地页到达」（活动入口去重），普通外部短链仅统计跳转点击。

## 数据库迁移说明

活动工作台及相关状态、归因、退款金额与索引演进均由 Flyway 统一管理（`marketing-app/src/main/resources/db/V001`–`V019`，含核心表二级索引），应用启动自动校验并执行增量迁移，无需手工逐条导入 SQL。
