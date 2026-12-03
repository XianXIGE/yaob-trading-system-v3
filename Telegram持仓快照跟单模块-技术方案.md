# 妖币交易系统 V3 — Telegram 持仓快照跟单模块 技术方案

| 项目 | 内容 |
|---|---|
| 版本 | v1.0 |
| 日期 | 2026-12-03 |
| 对应需求 | `Telegram信号交易模块需求规格说明书.md` v1.2（评审定稿） |
| 技术栈 | Java 21 / Spring Boot 3.3.2 / MyBatis-Plus 3.5.7 / MySQL 8 / Redis 7 + Vue3 / Vite / TS |
| 服务形态 | 全栈单体（沿用现有部署形态，不引入微服务） |
| 结论 | 架构可行；**M1 可与 M0 并行开发（仅干跑），实盘开启前 M0 必须验收** |

---

## 一、架构决策（Phase 0 / Phase 1）

| 决策点 | 选择 | 理由 |
|---|---|---|
| 项目结构 | 按功能组织：`com.yaob.telegram.{client,parser,diff,engine,service,entity,mapper,controller,dto}` | 与现有 `com.yaob.service` 分层不冲突；新功能内聚，便于回退 |
| 分层 | Controller（仅 HTTP）→ Service（业务编排）→ Mapper/Client（数据访问与外部调用） | 控制器不写业务逻辑；服务层不依赖 `HttpSession`/DTO |
| Telegram 客户端 | **JDK HttpClient + Jackson 自研 `TelegramApiClient`**，仅实现 `getUpdates` / `sendMessage` | 现有 `BinanceFapiService` 已用 JDK HttpClient；只调 2 个 API，引入 `telegrambots` 全量库收益低、依赖重 |
| 解析方案 | 纯函数正则/逐行解析（Pattern），**不接 LLM** | 样本是固定格式播报；纯函数可单测、零延迟、零外部依赖 |
| 认证 | 沿用现有 Session + CSRF + `getCurrentUser(session)` + `checkVip` | 不另起 JWT 体系；与现有账号/权限/审计一致 |
| API 风格 | REST，`/api/tg/**`，统一 `Result<T>` 包装 | 与前端 `request.ts` 一致 |
| 实时方案 | 后台单线程长轮询（`getUpdates` timeout=10s），非 SSE/WebSocket | 快照是状态、频率低；Bot API 原生支持长轮询，最省资源 |
| 错误处理 | 复用 `BusinessException` + 全局处理器；新增 `TgParseException` / `TgSourceException`；错误码见表 | 禁止把 Bot Token、币安返回体、SQL 回传前端 |
| 并发模型 | 轮询单线程；广播按用户并行；**单用户动作串行**（分段锁）；DB 唯一键兜底幂等 | 避免同用户并发开平仓竞争；不同用户互不阻塞 |
| 配置 | 全部环境变量 + 启动时集中校验（`@ConfigurationProperties` + `@Validated`） | 缺配置快速失败，不静默用默认值 |

---

## 二、模块结构与文件清单

### 2.1 后端新增

```
yaob-backend/src/main/java/com/yaob/telegram/
├── config/
│   ├── TgProperties.java                  # @ConfigurationProperties(prefix="tg")，启动时校验
│   └── TelegramClientConfig.java           # HttpClient Bean（构造期初始化，修复 L2 懒加载问题）
├── client/
│   └── TelegramApiClient.java              # getUpdates / sendMessage，超时、重试、Token 脱敏
├── parser/
│   ├── SnapshotParserService.java          # 纯函数：raw -> ParsedSnapshot
│   ├── ParsedSnapshot.java                 # record：account, expectedCount, messageTime, positions
│   └── ParsedPosition.java                 # record：symbol, direction, qty, currentPrice, entryPrice, leverage
├── diff/
│   ├── DiffEngine.java                     # 纯函数：目标 vs 当前 -> List<SyncAction>
│   └── SyncAction.java                     # record：OPEN/CLOSE/REVERSE/HOLD/CLOSE_ALL
├── engine/
│   ├── FollowRuleEngine.java               # 11 项闸口，返回 ValidationResult(rejectRule, rejectReason)
│   ├── SignalExecutionService.java         # 编排下单/落库/回执
│   └── IdempotencyGuard.java               # 快照-用户-动作唯一键校验
├── service/
│   ├── TelegramSourceService.java          # 信号源 CRUD、连接测试、全局暂停
│   ├── TelegramPollingService.java         # 长轮询、offset 推进、快照落库、广播
│   ├── FollowConfigService.java            # 用户订阅配置
│   └── TgQueryService.java                 # 快照/任务/统计查询（强制 user_id 过滤）
├── entity/                                 # TgSignalSource, TgFollowConfig, TgSnapshot, TgSyncTask
├── mapper/                                 # 4 个 MyBatis-Plus Mapper
├── dto/                                    # 请求/响应 DTO，带 @Valid 注解
├── controller/
│   └── TelegramFollowController.java       # 仅参数校验 + 调服务 + 包装 Result
└── exception/
    ├── TgParseException.java
    ├── TgSourceException.java
    └── TgErrorCode.java                    # 统一错误码
```

### 2.2 后端修改（既有文件）

| 文件 | 改动 |
|---|---|
| `ScanScheduler.java` | 新增第 5 个线程提交 `telegramPollingService.start()`；`stop()` 一并关闭 |
| `OpenPosition.java` | 新增 `source` 字段（`@TableField("source")`） |
| `schema.sql` | `open_positions` 加 `source` 列 + 4 张新表 |
| `db/migration_v3.14_tg_follow.sql` | 新迁移；不依赖 `AFTER reduce_price`（C4 教训） |
| `application.yml` | 新增 `tg:` 配置段（见第四节） |
| `WebConfig.java` | `/api/tg/**` 自动继承 Auth + CSRF 拦截器，无需改拦截器；仅追加 CORS 来源白名单如需 |
| `StrategyService.java` | `STRATEGY_TYPES` 增加 `"T"` 说明项？**不建议**——跟单仓不进策略选择列表，统计按 `source` 区分即可 |

### 2.3 前端新增 / 修改

```
yaob-web/src/api/tgFollow.ts                 # 类型化 fetch 封装，复用 request.ts
yaob-web/src/views/SignalSourceConfig.vue    # 管理员：Bot/群/白名单/连接/暂停
yaob-web/src/views/MyFollow.vue              # 用户：订阅、比例、杠杆、干跑/实盘
yaob-web/src/views/TgFollowLogs.vue          # 快照 + 同步日志
yaob-web/src/router/index.ts                 # 追加 /signal-follow 子路由
yaob-web/src/layouts/MainLayout.vue          # 菜单项（管理员可见配置页）
```

---

## 三、数据模型 DDL

### 3.1 需求修正（重要）

v1.2 需求写「`strategy` 记 `TG_FOLLOW`」与现有 `strategy CHAR(1) NOT NULL` **冲突**。定稿修正：

- `strategy = 'T'`（占位，满足 CHAR(1)）
- `source = 'TELEGRAM_FOLLOW'`（真正的区分维度，统计/日志/UI 全部按此字段）
- `tp_ratio` / `sl_ratio` 为 NOT NULL，跟单仓沿用现有兜底值 `-2.5` / `8`，保证 `tpSlFastLoop` 仍生效

> 同步修改需求文档对应两处描述，保持文档一致。

### 3.2 新表

```sql
-- 1. 系统级信号源（管理员配置，全局唯一启用）
CREATE TABLE IF NOT EXISTS `tg_signal_source` (
  `id`              BIGINT       NOT NULL AUTO_INCREMENT,
  `bot_token_enc`   TEXT         NOT NULL COMMENT 'CryptoUtil AES-GCM: Base64(iv):Base64(ct)',
  `chat_id`         VARCHAR(64)  NOT NULL,
  `chat_title`      VARCHAR(128) NULL,
  `sender_whitelist` JSON        NOT NULL COMMENT '白名单发送者用户名/ID数组',
  `account_name`    VARCHAR(64)  NOT NULL DEFAULT '熬鹰' COMMENT '消息头账号名，多主账号分流',
  `enabled`         TINYINT(1)   NOT NULL DEFAULT 0,
  `status`          VARCHAR(16)  NOT NULL DEFAULT 'DISCONNECTED',
  `last_update_id`  BIGINT       NOT NULL DEFAULT 0 COMMENT 'getUpdates 游标',
  `paused`          TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '管理员全局急停',
  `created_at`      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at`      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_chat` (`chat_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Telegram 信号源';

-- 2. 用户跟随配置
CREATE TABLE IF NOT EXISTS `tg_follow_config` (
  `id`             BIGINT       NOT NULL AUTO_INCREMENT,
  `user_id`        BIGINT       NOT NULL,
  `source_id`      BIGINT       NOT NULL,
  `account_name`   VARCHAR(64)  NOT NULL DEFAULT '熬鹰',
  `enabled`        TINYINT(1)   NOT NULL DEFAULT 0,
  `follow_pct`     DECIMAL(5,2) NOT NULL DEFAULT 5.00 COMMENT '跟随比例，上限 20',
  `leverage`       INT          NOT NULL DEFAULT 2,
  `max_positions`  INT          NOT NULL DEFAULT 3 COMMENT '跟单持仓数上限，≤15',
  `allow_open`     TINYINT(1)   NOT NULL DEFAULT 1,
  `allow_close`    TINYINT(1)   NOT NULL DEFAULT 1,
  `allow_reverse`  TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '0=反转仅告警',
  `cooldown_sec`   INT          NOT NULL DEFAULT 60,
  `max_age_sec`    INT          NOT NULL DEFAULT 300,
  `execution_mode` VARCHAR(8)   NOT NULL DEFAULT 'DRY' COMMENT 'DRY/LIVE',
  `last_sync_at`   DATETIME     NULL,
  `created_at`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_user_source_account` (`user_id`, `source_id`, `account_name`),
  CONSTRAINT `fk_tfc_user` FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_tfc_source` FOREIGN KEY (`source_id`) REFERENCES `tg_signal_source`(`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户跟随配置';

-- 3. 快照留痕
CREATE TABLE IF NOT EXISTS `tg_snapshot` (
  `id`            BIGINT       NOT NULL AUTO_INCREMENT,
  `source_id`     BIGINT       NOT NULL,
  `message_id`    BIGINT       NOT NULL,
  `sender`        VARCHAR(128) NULL,
  `account_name`  VARCHAR(64)  NULL,
  `raw_text`      TEXT         NOT NULL,
  `parsed_json`   JSON         NULL,
  `positions_json` JSON        NULL,
  `expected_count` INT         NULL,
  `parse_status`  VARCHAR(20)  NOT NULL COMMENT 'RECEIVED/PARSED/PARSE_INCOMPLETE/STALE/IGNORED',
  `message_time`  DATETIME     NULL,
  `received_at`   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_source_message` (`source_id`, `message_id`),
  KEY `idx_source_time` (`source_id`, `message_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Telegram 持仓快照';

-- 4. 差异动作与执行记录
CREATE TABLE IF NOT EXISTS `tg_sync_task` (
  `id`               BIGINT        NOT NULL AUTO_INCREMENT,
  `snapshot_id`      BIGINT        NOT NULL,
  `user_id`          BIGINT        NOT NULL,
  `source_id`        BIGINT        NOT NULL,
  `account_name`     VARCHAR(64)   NULL,
  `action`           VARCHAR(16)   NOT NULL COMMENT 'OPEN/CLOSE/REVERSE/HOLD/CLOSE_ALL',
  `symbol`           VARCHAR(32)   NULL,
  `direction`        VARCHAR(8)    NULL,
  `plan_qty`         DECIMAL(20,8) NULL,
  `leverage`         INT           NULL,
  `client_order_id`  VARCHAR(64)   NULL,
  `exchange_order_id` VARCHAR(64)  NULL,
  `status`           VARCHAR(16)   NOT NULL DEFAULT 'PENDING',
  `reject_rule`      VARCHAR(32)   NULL,
  `reject_reason`    VARCHAR(255)  NULL,
  `created_at`       DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at`       DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_idem` (`snapshot_id`, `user_id`, `action`, `symbol`),
  KEY `idx_user_status` (`user_id`, `status`),
  CONSTRAINT `fk_tst_snapshot` FOREIGN KEY (`snapshot_id`) REFERENCES `tg_snapshot`(`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_tst_user` FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='跟单差异动作/执行记录';

-- 5. 既有表变更
ALTER TABLE `open_positions`
  ADD COLUMN `source` VARCHAR(16) NOT NULL DEFAULT 'STRATEGY' COMMENT 'STRATEGY/MANUAL/TELEGRAM_FOLLOW' AFTER `strategy`,
  ADD KEY `idx_user_source_status` (`user_id`, `source`, `status`);
```

**迁移顺序**：`schema.sql` 与 `migration_v3.14_tg_follow.sql` 必须同时更新；迁移不得引用 `AFTER reduce_price`（C4 已知失败点）。加 CI 冒烟：干净库执行 schema → migration → 启动 → 核心 CRUD。

---

## 四、配置与环境变量

### 4.1 `application.yml` 新增段

```yaml
tg:
  api-base: ${TG_API_BASE:https://api.telegram.org}
  proxy: ${TG_PROXY:}                        # 可选，与 fapi 代理一致时填
  poll-timeout-sec: ${TG_POLL_TIMEOUT_SEC:10}
  poll-idle-ms: ${TG_POLL_IDLE_MS:500}
  max-age-sec: ${TG_SNAPSHOT_MAX_AGE_SEC:300}
  cooldown-sec: ${TG_SYNC_COOLDOWN_SEC:60}
  follow-pct-default: ${TG_FOLLOW_PCT_DEFAULT:5}
  follow-pct-max: ${TG_FOLLOW_PCT_MAX:20}
  max-positions: ${TG_MAX_POSITIONS:3}
  scan-keyword: ${TG_SCAN_KEYWORD:当前全部持仓}
```

### 4.2 `.env.example`（仅占位，真实 `.env` 入 `.gitignore`）

```
DB_PASSWORD=
REDIS_PASSWORD=
ADMIN_USER=
YAOB_ENCRYPTION_KEY=
TG_API_BASE=https://api.telegram.org
TG_PROXY=
TG_POLL_TIMEOUT_SEC=10
TG_SNAPSHOT_MAX_AGE_SEC=300
TG_FOLLOW_PCT_DEFAULT=5
TG_FOLLOW_PCT_MAX=20
```

**Bot Token 不进环境变量**：由管理员通过 `/api/tg/source` 提交，`CryptoUtil.encrypt()` 后入库；接口返回掩码 `sk-****abcd`，日志与异常一律脱敏。

---

## 五、核心实现设计

### 5.1 接入层 `TelegramApiClient`

- `getUpdates(offset, timeout, allowedUpdates=["message"])`：`offset = last_update_id + 1`；HTTP 超时 `timeout + 10s`。
- **启动跳过历史**：首次调用 `getUpdates(offset=-1, timeout=0, limit=1)` 取当前最大 `update_id`，落库为 `last_update_id`，随后从 `+1` 开始——满足「只读最新、不回溯」。注意 `offset=0` 返回的是队列里**最早**的未确认消息，不能用于跳历史；已按此修正实现。
- 长轮询循环：`timeout=10s`，无消息则 `sleep(pollIdleMs)` 继续；异常退避 1s→2s→4s→最大 30s。
- `sendMessage(chatId, text)`：用于私聊回执（**不回原群**）。
- HTTP 状态码：401/403 → `TgSourceException` 并置 `status=ERROR` + 告警；429 → 按 `retry_after` 退避；5xx → 重试 2 次。
- 与现有 `BinanceFapiService` 不同：HttpClient 在构造期初始化，避免 L2 懒加载竞态。

### 5.2 解析层 `SnapshotParserService`（纯函数）

输入：`rawText` → 输出 `ParsedSnapshot`。

1. 首行匹配 `(?<account>.+)当前全部持仓` → `account`、`isSnapshot=true`；不匹配返回 `IGNORED`。
2. `持仓数量：(\d+)` → `expectedCount`。
3. 定位 `^\d+\.\s*币种：(\S+)` 分块，逐块正则提取：
   - 方向 `方向：(做多|做空|LONG|SHORT)`
   - `持仓量：([\d.]+)\s*(\S+)`
   - `当前价格：([\d.]+)`
   - `开仓均价：([\d.]+)`
   - 杠杆从币种行 `\|\s*(\d+)x`
4. `更新时间：(.+?)\s*UTC\+8` → `LocalDateTime`（`DateTimeFormatter` 固定模式）。
5. 校验：`positions.size() == expectedCount` 否则 `PARSE_INCOMPLETE`；`messageTime` 距当前 > `max-age-sec` 否则 `STALE`；`symbol` 必须匹配 `^[A-Z0-9]+USDT$` 且调用 `fapi.exchangeInfo` 校验有效（可缓存 1h）。
6. 强平价、保证金、盈亏等字段仅原文留档，不进 `ParsedPosition`。

**单测样本**：直接用需求第 7 章真实样本（ANTUSDT 做空），另造多持仓、数量为 0、缺字段、噪音、过期 5 类 fixture。

### 5.3 差异引擎 `DiffEngine`（纯函数）

```
输入：ParsedSnapshot.positions（目标）+ 该用户 OPEN 且 source=TELEGRAM_FOLLOW 的持仓（当前）
输出：List<SyncAction>

目标 key = (symbol, direction)
当前 key = (symbol, direction)

- 目标有、当前无 → OPEN
- 当前有、目标无 → CLOSE（逐腿）
- 同 symbol 但方向相反 → REVERSE（allow_reverse=0 时产出 ALERT 不产出动作）
- key 相同 → HOLD（不产出交易动作，仅记 HOLD 日志）
- expectedCount == 0 且当前非空 → CLOSE_ALL
```

数量口径（OPEN/REVERSE 的开仓腿）：
```
targetMargin = 用户总资产(fapi.account.totalMarginBalance) × follow_pct / 100
qty = targetMargin × leverage / parsedPosition.currentPrice
leverage = min(cfg.leverage, fapi.getMaxLeverage(symbol))
```
单调递增动作列表，确定性输出；单测覆盖 5 种组合。

### 5.4 风控闸口 `FollowRuleEngine`

返回 `ValidationResult(ok, rejectRule, rejectReason)`，按序短路（编号与需求 FR-08 一致）：

| # | 规则 | 实现 |
|---|---|---|
| 1 | 订阅启用 & VIP 有效 & 未暂停 | `userService.checkVip` + `cfg.enabled` + `source.paused` |
| 2 | 快照白名单/时效/完整 | `parse_status == PARSED` |
| 3 | 幂等 | `IdempotencyGuard` 查 `uk_idem`，插入冲突即 REJECTED |
| 4 | 三级熔断 | 复用现有熔断判定（抽取为 `CircuitBreakerService` 供两侧调用） |
| 5 | 跟单持仓上限 | `count(source=TELEGRAM_FOLLOW) < min(cfg.max_positions, 15)` |
| 6 | 跟随比例上限 | `follow_pct <= min(cfg.follow_pct, TG_FOLLOW_PCT_MAX)` |
| 7 | 杠杆上限 | `leverage <= cfg.leverage && <= getMaxLeverage` |
| 8 | 标的校验 | `ExcludedSymbol` + exchangeInfo |
| 9 | 余额 | `availableBalance >= targetMargin` |
| 10 | 冷却 | `now - cfg.last_sync_at >= cooldown_sec` |
| 11 | 动作类型 | `allow_open/allow_close/allow_reverse` |

**依赖抽取**：现有三级熔断逻辑散落在 `TradeEngineService`（1407 行 God Class）。抽取 `CircuitBreakerService` 是 M1 的前置子任务，注意只搬逻辑不改阈值，避免影响策略 A–H。

### 5.5 执行层 `SignalExecutionService`

- **开仓**：`setLeverage` → `fapi.newOrder(sym, side, qty, posSide, key, secret)`；`posSide` 按 `PositionModeUtil.isHedge(user)` 决定（LONG/SHORT 或 BOTH）。成功后 `open_positions` 写 `source=TELEGRAM_FOLLOW, strategy='T'`。
- **平仓**：`fapi.closePosition(...)` → 确认成交 → `PositionCloseService.closePositionRecord(...)`（`@Transactional` 原子归档）。Hedge 逐腿调用，禁止净额平仓（H8）。
- **事务边界**：DB 写入与远程下单无法同一事务；采用「先远程、后落库 + 失败补偿」：远程成功但落库失败 → 记 `FAILED` 并进入对账任务，禁止盲目重试下单（防重复开仓）。
- **重试**：仅网络/5xx 重试 2 次（指数退避）；4xx 不重试。
- **回执**：`sendMessage` 私聊用户；失败仅告警，不影响交易结果落库。

### 5.6 并发与幂等

- `TelegramPollingService` 单线程长轮询，避免多实例重复拉同一 Bot（若多副本部署需 Redis 分布式锁 `tg:poller:{sourceId}`，TTL = timeout + 5s）。
- 广播：`CompletableFuture` 按用户并行；单用户用 `ConcurrentHashMap<Long, ReentrantLock>` 分段锁串行执行动作。
- 幂等三级：DB 唯一键 `uk_source_message`（快照）、`uk_idem`（动作）、`IdempotencyGuard` 预检。
- 缓存：`exchangeInfo` / `getMaxLeverage` 缓存 1h，Redis TTL 必须设置，写后失效。

### 5.7 错误码与日志

| 错误码 | 场景 | HTTP |
|---|---|---|
| 4001 | 参数校验失败 | 400 |
| 4003 | 未订阅/非 VIP | 403 |
| 4004 | 快照解析不完整/过期 | 422 |
| 4009 | 闸口拒绝（附 `rejectRule`） | 422 |
| 5001 | Telegram 接口异常 | 502 |
| 5002 | 下单异常 | 502 |

日志结构化（JSON），固定字段 `traceId/userId/snapshotId/sourceId/action/symbol/status`；**Token/Secret 永不入日志**；全局异常处理器不回传 `e.getMessage()` 原文（H3）。

---

## 六、REST API

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| POST | `/api/tg/source` | 管理员 | 保存信号源（Token 加密，返回掩码） |
| GET | `/api/tg/source` | 管理员 | 查看配置（Token 掩码） |
| POST | `/api/tg/source/test` | 管理员 | 连通性 + 群权限 + BotFather 隐私模式提示 |
| POST | `/api/tg/source/pause` | 管理员 | 全局急停/恢复（不自动平仓） |
| GET | `/api/tg/sources` | 用户 | 可订阅源列表 |
| POST | `/api/tg/follow` | 用户+VIP | 订阅/更新（DTO 带 `@Valid`） |
| POST | `/api/tg/follow/toggle` | 用户+VIP | 启用/停用 |
| GET | `/api/tg/follow` | 用户 | 我的跟随配置 |
| GET | `/api/tg/snapshots` | 用户 | 快照列表（强制 user 可见性过滤） |
| GET | `/api/tg/sync-tasks` | 用户 | 同步任务日志 |
| POST | `/api/tg/sync-tasks/{id}/retry` | 用户+VIP | 人工重试失败动作 |
| GET | `/api/tg/stats` | 用户 | 跟随统计（按 source 过滤） |
| GET | `/api/tg/health` | 管理员 | 轮询线程状态、最后快照时间、最后错误 |

所有写接口自动继承 `WebConfig` 的 CSRF + Auth 拦截器；资金类接口额外 `checkVip` + `OperationLog`。

---

## 七、测试策略（Phase 5）

| 层级 | 内容 |
|---|---|
| 单测 | `SnapshotParserService`（真实样本 + 5 类 fixture）；`DiffEngine`（5 种组合）；`FollowRuleEngine`（11 项闸口逐条）；数量口径计算；`TelegramApiClient` 用 MockWebServer |
| 集成 | 测试容器 MySQL + Redis：订阅→快照落库→干跑→闸口→任务记录→日志；幂等重放；只平跟单仓；Hedge 逐腿；事务回滚 |
| 冒烟 | 启动后 `curl /api/tg/health`；管理员保存源（用测试 Token）；`curl /api/tg/follow` 返回 200；检查 CSRF 403 路径 |
| 前端集成 | `pnpm dev` 代理到 8100；验证登录 → CSRF → 订阅 → 日志加载态/错误态；4xx 不重试、5xx 最多 3 次 |
| 安全 | 越权读他人配置/日志；Token 掩码与日志脱敏；SQL 注入；CSRF；误平策略仓；照搬主账号金额检查 |

**验收门槛**：编译零错误 + 冒烟通过 + 关键单测全绿；实盘另需 M0 验收签字。

---

## 八、M0 前置项（实盘上线硬依赖）

来源：`代码审查报告.md`。**M1 可与 M0 并行开发，但开启 `execution_mode=LIVE` 前必须全部验收**。

### 8.1 Wave 1 — 凭据与部署（最高优先，先轮换再开发）

| ID | 来源 | 问题与位置 | 修复动作 | 验收标准 |
|---|---|---|---|---|
| M0-01 | C1 | 管理员明文口令/BCrypt 硬编码于 `db/schema.sql:149-159`；`ON DUPLICATE KEY UPDATE is_admin=1` | 删除明文注释；口令改环境变量注入 + 首登强制修改；移除自动提权；**轮换管理员口令**并审计 `operations_log` | 仓库 grep 无明文口令；旧口令登录失败；`operations_log` 无异常管理操作 |
| M0-02 | C2 | DB 口令入 `application.yml.bak` 并随 jar 打包；MySQL 3307/Redis 6380 映射公网；Redis 无密码 | 删 `.bak`；`.gitignore` 加 `*.bak`；pom 排除；端口绑 `127.0.0.1` 或内网 network；Redis 设 `requirepass`；**轮换 DB 口令**；清理 git 历史 | jar 内无 `*.bak`；外部端口不可达；无密码 Redis 连接被拒 |
| M0-03 | C3 | 迁移脚本把币安 API Key/Secret 明文落库 `scripts/migrate_v2_to_v3.py:118-146`；`CryptoUtil.decrypt:76-79` 无冒号返回明文 | 迁移脚本改用 AES-GCM；批量加密历史明文；**收紧 `decrypt()` 兼容分支**（新模块禁止明文回退）；确认币安 API **关闭提币 + IP 白名单** | 全库 `isEncrypted(binance_api_secret)=true`；关闭提币截图；IP 白名单配置留档 |

### 8.2 Wave 2 — 数据一致性（跟单落库正确性前提）

| ID | 来源 | 问题与位置 | 修复动作 | 验收标准 |
|---|---|---|---|---|
| M0-04 | C4 | `schema.sql:59-81` 缺 7 列，迁移 `migration_v3.13_realtime.sql:57` 依赖 `AFTER reduce_price` 必失败 | 补齐 `risk_state/defense_price/target_price/protect_price/reduce_price/atr/atr_stop_price` 及后续迁移；去掉 `AFTER` 依赖；加 CI 干净库冒烟（schema→migration→启动→CRUD） | 干净库全流程通过；CI 任务存在 |
| M0-05 | H4 | 平仓/归档/统计多步写库无 `@Transactional`；`PositionService.java:49,185` | 加 `@Transactional(rollbackFor=Exception.class)`（经代理调用）；中途失败整体回滚；加对账补偿 | 注入失败测试：无「链上已平、库里仍 OPEN」残留 |
| M0-06 | H6 | 手动平仓 `PositionController.java:49-63` 无 VIP 校验 | 加 `checkVip` + 二次确认 + `OperationLog` | 免费用户调用返回 403；操作日志有记录 |
| M0-07 | H8 | `positionSide` 死变量，Hedge 双向持仓只按净额平一腿 `PositionService.java:80,89-90` | 逐腿平仓，LONG/SHORT 分别带 `positionSide` 下单 | 构造双向持仓，两腿均被平且数量正确 |

### 8.3 Wave 3 — 资金数学与风控（跟单数量口径前提）

| ID | 来源 | 问题与位置 | 修复动作 | 验收标准 |
|---|---|---|---|---|
| M0-08 | C5-2 | 回测止盈止损单位错配 100 倍 `BacktestRunner.java:105-108,128-133` | 统一收益率口径（同为小数或同为百分数） | 单测：8% 与 800% 结果不同且符合预期 |
| M0-09 | C5-3 | 单笔风险上限恒不触发 `TradeEngineService.java:1189-1193`（`minRiskFloor == thisRisk`） | 改为基于用户档位与总资产上限取较小者 | 单测：超限场景确实被拒绝并记录原因 |
| M0-10 | C5-4 | 模拟盘排序方向反了 `SimTradeService.java:169-177` | 互换 `Double.compare` 参数；补单测 | 单测：选到涨幅最大候选 |
| M0-11 | C5-1 | 注册/登录缺字段 NPE `UserService.java:155,194` | DTO 加 `@NotBlank` + Controller `@Valid` | 缺字段请求返回 400 而非 500/NPE |

### 8.4 强烈建议同步（不阻塞 M1，阻塞生产）

| ID | 来源 | 问题 | 修复 |
|---|---|---|---|
| M0-12 | H2 | 全站 HTTP + `secure=false` + 通配 CORS | 上 HTTPS/443 + HSTS；`SERVER_COOKIE_SECURE=true`；CORS 精确 `https://` 来源 |
| M0-13 | H3 | 全局异常回传原始 `e.getMessage()` 且统一 503 | 固定文案 + 关联 ID；参数异常 400；不回传内部消息 |
| M0-14 | H5 | 全链路 `@Valid` 命中 0 | 全量 DTO 加校验注解 + Controller `@Valid` |
| M0-15 | L4 | 零测试 | 至少补 `TradeMath` / 盈亏 / 风控 / 本模块解析器的单测 |

### 8.5 依赖顺序

```
Wave 1 (凭据)  ──► Wave 2 (数据一致性) ──► Wave 3 (资金数学)
     │                    │                      │
     └────────────────────┴──────────────────────┘
                          ▼
                  M0 验收签字 → 允许 LIVE
        M1 开发可与 Wave 1/2/3 并行，但仅 DRY 模式
```

---

## 九、里程碑与交付物

| 阶段 | 内容 | 交付 |
|---|---|---|
| M0 | 上述 11 项硬前置 + 建议项 | 修复清单 + 测试证据 + 验收签字 |
| M1 | 接入/解析/差异/闸口/干跑/三页前端 + 全局急停 | 可运行 jar + 前端构建 + 冒烟报告；仅 DRY |
| M2 | 私聊回执、Hedge 逐腿、对账补偿、人工重试、CLOSE_ALL | 小流量 LIVE 灰度 |
| M3 | 数量再平衡、多信号源、统计看板 | 完整功能 |

---

## 十、遗留风险

| 风险 | 缓解 |
|---|---|
| Telegram Bot 隐私模式导致群消息收不到 | `/setprivacy` 关闭隐私模式；`/api/tg/source/test` 显式检测并提示 |
| 多副本部署重复轮询 | Redis 分布式锁 `tg:poller:{sourceId}` |
| 主账号快照格式变更 | 解析器版本化 + `PARSE_INCOMPLETE` 一律不执行 + 告警 |
| 熔断逻辑抽取影响策略 A–H | 只搬不改阈值；回归测试对比抽取前后判定结果 |
| `open_positions.strategy` CHAR(1) 冲突 | 已修正为 `strategy='T'` + `source` 区分；同步改需求文档 |
