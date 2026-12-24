# 序 · 营销工作台（Marketing Platform）

一套面向高并发营销场景的模块化单体平台：把工作空间身份、优惠券全生命周期、渠道短链归因、4 视图活动工作台、流量预测与预热、异步秒杀，以及核销退款闭环整合在同一工程中。

A modular monolith for high-concurrency marketing: workspaces and auth, coupon lifecycle, attributed short links, a four-view campaign console, traffic forecast and warmup, async seckill, and in-store redemption/refund. See the Chinese sections below for the full guide.

**License:** [Apache License 2.0](LICENSE). The `marketing-shortlink` module is adapted from [nageoffer/shortlink](https://github.com/nageoffer/shortlink) (Apache-2.0); see [NOTICE](NOTICE).

---

## 核心技术亮点

- **高并发秒杀全链路零打库与防超卖/防少卖**：
  - **前置零查写库**：C 端鉴权跳过工作空间加载，结合 L1 Caffeine + L2 Redis + Pub/Sub 跨节点失效与会话续期节流实现热路径 0 DB；落地页访问凭证采用自包含 HMAC-SHA256 纯 CPU 验签 + 预生成雪花 `visitId` 有界队列 200ms 批量落库（匿名凭证默认 Redis NX 单用户绑定）；活动/渠道/投放/券窗快照走 L1+L2+Pub/Sub 缓存，合并单次 1 RTT 限流 Lua，新客/会员资格由 Redis Hash + 老客 L1 + 新客 120s 防并发占位锁承接。
  - **先扣 Redis、后落库 + 崩溃防少卖**：方案未分配库存（`offer_plan.inventory_qty`）与活动投放池（`offer_inventory.quantity`）严格隔离并满足数量守恒；Redis 库存、限领、票据与在途索引统一采用 `offer:plan:{planId}:*` Cluster Hash Tag 同槽 Lua 原子预扣（99% 售罄/超限请求 0 MySQL 读写，1% 抢中请求以预生成雪花 `tid` 仅走 2 条 INSERT 短事务）；后台 Sweeper 定时扫描同槽 `pending` ZSet 超时项，以 Fencing Tombstone 线性化封死慢事务并精准回补库存与用户限领配额，彻底杜绝崩溃少卖。
  - **无活动级热点锁落库 + K5 查单零库 + Outbox 瘦身加速**：`commit()` 引入用户-方案点锁锚点表 `offer_user_quota(user_id, plan_id)`（事务外 auto-commit 初始化）替代活动级 `offer_inventory FOR UPDATE`，事务末尾执行乐观条件 `claimOne` 立即提交；前端查单升级为阶梯指数退避 + 全抖动 + 服务端 `pollAfterMs` 反压，后端复用同槽 K5 Hash 与 5s 独立负缓存实现 0 DB 查单；秒杀异步发券通过 `VoucherLifecycleHook` SPI 收敛 3 级级联事件为 1 级（异常降级补发 `coupon.claim`），`OutboxPublisher` 支持单 SQL 批量抢占、按 `userId` 分片并发投递与事务提交后即时唤醒，兼容本地投递与 RocketMQ 批量发送双模式。
- **短链投放归因与压测演练**：
  - 活动直达落地页（`/a/{activityId}`）与推广短链解耦，按需生成活动主短链及 `?c=渠道码`，Redisson 布隆过滤器（`shortlink:bloom:uri`）配合启动自动恢复防穿透，302 跳转访问统计通过有界队列异步批量写入 Outbox。
  - 工作台「高级保障」内置历史到场率校准、压测容量基线录入、基于 Redis Lua 滑动窗口的动态限流（单用户 + 活动总额 + 渠道配额）、6 项分级预热检查与 Outbox 消息积压/排空观测，支撑大促前压测演练与开场保障。

## 功能概览

- **4 视图活动工作台**：收拢为「活动配置（`setup`）→ 推广入口（`promote`）→ 实时与复盘（`analytics`）→ 高级保障（`guard`）」4 个核心视图，同时保留历史 7 步路由自动重定向；支持草稿续存、服务端发布前阻断检查与幂等提交。
- **券库、券包与核销退款闭环**：券库支持方案创建、追加发行量、编辑与停发；用户端「我的券」聚焦出示核销码与订单退款记录；商家核销台支持查券、优惠试算、一步核销与整单退款（采集订单金额与退款金额）。
- **个人工作空间与权限隔离**：新账号默认建立个人工作空间，服务端会话（`identity:session:{token}`）结合 `iam_user.session_version` 校验身份与权限，隔离商家工作台与普通领券用户路由。

## 架构

Maven 多模块 Java 17 / Spring Boot 3 单体，前端为独立的 Vue 3 控制台。

| 模块 | 职责 |
| --- | --- |
| `marketing-app` | 启动入口、全局配置与 Flyway 数据库迁移脚本（`V001`–`V020`） |
| `marketing-common` | 公共结果模型、鉴权上下文、Redis 键策略与 Outbox/Inbox 基础设施 |
| `marketing-identity` | 注册登录、工作空间、多端会话与密码安全 |
| `marketing-coupon` | 优惠方案（`offer_plan`）、投放池（`offer_inventory`）、领券票据（`claim_ticket`）与核销退款 |
| `marketing-campaign` | 活动工作台、渠道归因、到场率校准、预测限流、预热与消息观测 |
| `marketing-shortlink` | 短链生成、布隆防穿透、302 跳转与异步访问统计（源自 nageoffer/shortlink） |
| `console-vue` | 商家 4 视图管理台、核销台与公开活动落地页 |

默认配套 MySQL 8 与 Redis 7。RocketMQ 默认关闭（`marketing.mq.enabled=false`），使用进程内可靠 Outbox 投递；需要外部 Broker 时开启 `marketing.mq.enabled=true`。

## 快速开始（一键启动）

前置环境：JDK 17+、Maven（可直接用仓库自带 `./mvnw`）、Node.js 20+（或 18+）、Docker。

### 1. 准备本地环境变量

```bash
cp .env.example .env
# 将 MYSQL_PASSWORD 修改为你自己的强密码，不要使用示例值
```

可选：复制 `marketing-app/src/main/resources/application-local.yaml.example` 为 `application-local.yaml`（已加入 `.gitignore`），用于本地个性化覆盖。

### 2. 一键拉起基础设施容器

```bash
docker compose up -d
```

> `docker-compose.yml` 仅负责启动本地 MySQL 8、Redis 7 与 RocketMQ（NameSrv + Broker）容器，**不挂载初始化 SQL**；数据库表结构与索引由后端 Flyway 自动迁移。

### 3. 启动后端服务（自动执行 Flyway 迁移）

```bash
set -a && . ./.env && set +a
./mvnw -pl marketing-app -am spring-boot:run
```

- 服务地址：`http://127.0.0.1:9100`
- 业务探活：`GET http://127.0.0.1:9100/api/health`（检测 MySQL、Redis 与 Outbox 积压/死信状态，核心依赖异常返回 HTTP 503）
- Actuator 探针：`GET http://127.0.0.1:9100/actuator/health`（暴露 `health`、`info`、`metrics`，开启优雅停机 `server.shutdown=graceful`）
- 数据库迁移：应用启动时由 Flyway 自动按序执行 `marketing-app/src/main/resources/db/V001*.sql` 至 `V020*.sql`（包含领域表重构、活动级库存隔离、会话版本控制、核心表二级索引及 `V020` 秒杀优化表与索引）。默认 `FLYWAY_ENABLED=true`；若接入存量库且缺少 `flyway_schema_history`，请先备份并核对已执行版本后，首次启动显式配置 `FLYWAY_BASELINE_ON_MIGRATE=true` 与 `FLYWAY_BASELINE_VERSION`。

### 4. 启动前端控制台

```bash
cd console-vue
npm install
npm run dev
```

打开 `http://127.0.0.1:5173`。开发环境 `/api` 自动代理到 `VITE_API_ORIGIN`（默认 `http://127.0.0.1:9100`）。通过页面注册功能创建账号，不要使用任何预置默认密码。

## 配置说明

| 变量 | 含义 |
| --- | --- |
| `MYSQL_URL` / `MYSQL_USER` / `MYSQL_PASSWORD` | 数据库连接信息，密码必填，无默认值 |
| `MYSQL_PORT` | `docker-compose.yml` 映射的 MySQL 端口，默认 `3306` |
| `REDIS_HOST` / `REDIS_PORT` / `REDIS_PASSWORD` | Redis 连接信息，无密码可留空 |
| `FLYWAY_ENABLED` / `FLYWAY_BASELINE_ON_MIGRATE` / `FLYWAY_BASELINE_VERSION` | Flyway 自动迁移开关与存量库基线参数（默认开启自动迁移） |
| `SERVER_PORT` | 后端监听端口，默认 `9100` |
| `SHORTLINK_PUBLIC_BASE_URL` | 后端拼接短链对外访问前缀 |
| `VITE_PUBLIC_SHORTLINK_ORIGIN` | 前端展示短链时使用的对外源地址（留空则跟随当前访问来源） |
| `VITE_API_ORIGIN` | 前端开发代理指向的后端地址 |

## 生产部署与 HTTPS

生产部署脚本位于 `deploy/`，CI/CD 工作流位于 `.github/workflows/deploy.yml`：
- Pull Request 到 `main` 时自动运行后端单元测试、前端模型测试与构建、真实 MySQL + Redis 集成测试及 Nginx 配置渲染测试；仅 `push` 到 `main` 分支且通过全部验证后触发生产发布。
- 主机地址、SSH 密钥和 `known_hosts` 均通过 GitHub Secrets（`DEPLOY_HOST`、`DEPLOY_SSH_KEY`、`DEPLOY_KNOWN_HOSTS`）注入，对外短链域名通过仓库变量 `PUBLIC_SHORTLINK_ORIGIN` 配置，仓库内不硬编码任何个人服务器 IP 或域名。
- 生产机使用独立的 `compose.yaml`（仓库根目录 `docker-compose.yml` 仅用于本地依赖）。`deploy/remote-deploy.sh`（发布后同步至服务器 `/opt/marketing-platform/deploy.sh`）与 `deploy/nginx/enable-https.sh` 会自动识别实际 Compose 文件，并在部署时生成 `compose.deploy.yml` 关闭应用内 Flyway，由发布脚本完成迁移前备份与增量 SQL 升级。

启用 HTTPS 示例（需先将目标域名 `@` 与 `www` 的 A 记录指向服务器并放行 80/443 端口）：

```bash
PUBLIC_DOMAIN=example.com EXPECTED_PUBLIC_IP=<服务器公网IP> \
  bash /opt/marketing-platform/nginx/enable-https.sh you@example.com
```

随后在服务器 `.env`（勿提交至仓库）中配置对外源地址，并重建应用容器：

```bash
# 服务器 .env 中设置：PUBLIC_ORIGIN=https://example.com
# compose.yaml 会将其映射为 CONSOLE_BASE_URL、SHORTLINK_PUBLIC_BASE_URL 与 MARKETING_WEB_CORSALLOWEDORIGINS_0
docker compose -f compose.yaml -f compose.deploy.yml -f docker-compose.https.yml up -d --no-deps app
```

证书签发与续期默认使用 `certbot/certbot:v2.11.0`；若本机已有该镜像则通过 `--pull never` 直接复用，无本地镜像且 Docker Hub 超时时自动回退至镜像源（可通过 `CERTBOT_IMAGE`、`CERTBOT_IMAGE_MIRROR` 覆盖）。

## 测试与验证

```bash
# 后端单元测试
./mvnw test

# 前端模型与公开链接测试
npm --prefix console-vue run test:models

# Nginx HTTPS 配置渲染脚本测试
python3 deploy/nginx/test_render.py
```

依赖真实 MySQL 与 Redis 的集成测试（`RealRedisMysqlIT`、`AllocationRedisMysqlIT`、`CampaignRedisOperationsIT`）默认跳过，显式开启方式：

```bash
MARKETING_IT=true MYSQL_PASSWORD=<your-password> REDIS_PORT=6379 \
  ./mvnw -pl marketing-app -am test -Dtest='*IT'
```

## 文档索引

- [架构设计与工程取舍](docs/design-differences.md)
- [活动投放、主链与发布检查](docs/activity-distribution.md)
- [活动统计、预测、限流与预热](docs/campaign-operations.md)
- [简单版工作空间](docs/simple-workspace.md)
- [活动工作台路由与状态](docs/workspace-flow.md)

## 致谢与许可

本项目以 [Apache License 2.0](LICENSE) 开源。

短链模块改编自 [nageoffer/shortlink](https://github.com/nageoffer/shortlink)（Apache-2.0）。按该许可证要求，原作者的权利声明见 [NOTICE](NOTICE)。
