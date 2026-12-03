# 妖币交易系统 V3 — Telegram 持仓快照跟单模块 需求规格说明书（SRS）

| 项目 | 内容 |
|---|---|
| 版本 | **v1.2（评审定稿）** — 核心模型：持仓快照差异跟单；默认参数已确认 |
| 日期 | 2026-12-03 |
| 适用系统 | yaob-trading-system-v3（Java 21 / Spring Boot 3.3.2 / MyBatis-Plus / MySQL 8 / Redis 7 + Vue3） |
| 不改动 | 现有策略 A–H 逻辑、`TradeEngineService` 扫描/平仓主流程 |

---

## 0. 修订记录

| 版本 | 日期 | 说明 |
|---|---|---|
| v1.0 | 2026-12-03 | 初稿：按「信号指令 → 开平仓」设计 |
| v1.1 | 2026-12-03 | 依据评审：默认 Bot API、只读最新消息、系统级信号群广播跟随用户；真实样本为**持仓快照**，核心改为「快照解析 → 目标持仓 → 差异同步」 |
| v1.2 | 2026-12-03 | 评审定稿：7 项待确认全部按建议确定——跟随比例默认 5%/上限 20%、多主账号按账号名分别订阅、反转默认先平后开、MVP 不调数量、快照时效 300s、回执走 Bot 私聊、MVP 三页前端 |

---

## 1. 背景与目标

### 1.1 背景

现有系统由内置策略 A–H 驱动 `scanLoop()` 开仓、`tpSlFastLoop()` 止盈止损平仓。现需引入外部主账号（样本中称「熬鹰」）的持仓播报，让跟随用户按自身资金比例同步持仓：主账号有的仓位跟随开，主账号平掉的跟随平。

关键认知：**样本消息是「持仓快照」（目标状态），不是「开平仓指令」（事件）**。因此执行模型必须是「状态对比 + 差异同步」，而非「收到指令即下单」。

### 1.2 已确认的关键决策

| 项 | 决策 |
|---|---|
| 接入方式 | 默认 Telegram Bot API；不启用 MTProto 用户账号 |
| 读取范围 | **只读最新消息**，不回溯历史；快照是状态，取最新一条即可 |
| 信号源归属 | **系统级信号群**：管理员配置一个 Bot + 一个群，所有跟随用户订阅并各自按比例同步 |
| 解析基准 | 以第 7 章真实样本为准，结构化模板解析 |
| 跟随比例 | 默认 **5%**，上限 **20%** |
| 多主账号 | 按消息头账号名（如「熬鹰」）**分别订阅、独立持仓视图** |
| 反转策略 | 默认**先平后开**（REVERSE），用户可改为仅告警 |
| 数量再平衡 | MVP 同向 HOLD 不调数量；P1 按偏差阈值再平衡 |
| 快照时效 | 默认 **300 秒** |
| 回执方式 | Bot **私聊用户**，不回原群 |
| 前端范围 | MVP 三页：信号源配置 / 我的跟随 / 日志；统计 P1 |

### 1.3 目标

| 编号 | 目标 | 衡量 |
|---|---|---|
| G1 | 系统级 Bot 稳定接收最新快照消息，过滤噪音与旧消息 | 快照识别准确率 100% |
| G2 | 准确解析目标持仓列表，解析完整性可校验 | 规范样本解析准确率 ≥ 98% |
| G3 | 差异同步：跟随用户持仓收敛到目标状态，且严格用户隔离 | 越权/误平他仓为 0 |
| G4 | 资金隔离：不照搬主账号金额、杠杆，按跟随用户自身资金计算 | 照搬主账号数值为 0 |
| G5 | 全链路可追溯：快照 → 差异动作 → 订单 → 回执 | 每笔订单可回溯到 message_id |

### 1.4 非目标

- 不修改策略 A–H 逻辑；不预测行情；不评价主账号信号质量。
- 不读取历史群消息；不做群聊对话、消息导出、多交易所接入。
- 不照搬主账号的保证金、盈亏、强平价、杠杆到跟随账户。
- 不新增提币、转账等资金划转能力。

---

## 2. 现状与约束（对齐现有系统）

### 2.1 可复用的现有能力

| 现有能力 | 位置 | 复用方式 |
|---|---|---|
| 开仓下单 | `TradeEngineService:1283` → `fapi.newOrder(sym, side, qty, posSide, key, secret)` | 直接调用，不重写签名 |
| 平仓下单 | `BinanceFapiService.closePosition(sym, qty, side, posSide, ...)` | Hedge 传 LONG/SHORT，单向传 BOTH + reduceOnly |
| 杠杆设置 | `fapi.setLeverage(sym, lev, ...)` + `getMaxLeverage` 自动降级 | 沿用「超上限自动降级」逻辑（`:1266-1276`） |
| 持仓落库 | `openPositionMapper.insert(op)` / `findOpenByUserId(userId)` | 复用，新增 `source` 字段区分 |
| 平仓落库 | `PositionCloseService.closePositionRecord(...)` | 复用其 `@Transactional` 原子归档/统计 |
| 持仓模式 | `User.positionMode` / `marginMode`、`isHedge(user)` | 跟随用户用自己的模式，不照搬快照的「全仓」 |
| 风控 | 三级熔断（日 5% / 周 10% / 回撤 20%）、最大持仓 15、止损冷却 | 作为同步执行前闸口 |
| VIP / 权限 | `userService.checkVip(user)`、`getCurrentUser(session)` | 订阅与实盘同步前置条件 |
| 凭据加密 | `CryptoUtil` AES-GCM（`Base64(iv):Base64(ciphertext)`） | 加密系统级 Bot Token |

### 2.2 硬约束

1. **只管自己的仓**：跟随用户可能同时跑策略 A–H 或手动持仓。跟单模块**只能操作 `source=TELEGRAM_FOLLOW` 的持仓**，绝不可平掉非跟单持仓。
2. **不照搬主账号数值**：快照中的 `保证金 455623.22 USDT`、`持仓量 8095.24 ANT`、`实际杠杆 1.94x`、`强平价 163.58` 均为主账号数据。跟随用户按自身总资产 × 跟随比例重算数量与杠杆。
3. **资金相关严重问题须先修复**：`代码审查报告.md` 的 C1–C5、H4、H6、H8（明文凭据、schema 缺列、单笔风控恒不触发、平仓无 VIP 校验、Hedge 只平净额）是上线前置条件。
4. **schema 同步**：新增字段/表必须同时更新 `schema.sql` 与迁移脚本，并加干净库冒烟测试（C4 教训）。
5. **单笔风控上限当前失效**（C5-3）：本模块须实现独立有效的仓位/风险上限，不依赖该失效逻辑。

---

## 3. 术语

| 术语 | 含义 |
|---|---|
| 信号源 | 系统级一个 Telegram Bot + 一个群，由管理员配置，广播给所有跟随用户 |
| 快照 | 主账号某一时刻的持仓播报消息，表达「目标状态」 |
| 目标持仓 | 从快照解析出的 `{symbol, direction, qty, currentPrice, leverage}` 列表 |
| 跟随用户 | 订阅信号源、按自身资金比例同步持仓的用户 |
| 差异同步 | 对比目标持仓与跟随用户当前跟单持仓，生成开/平/反转动作并执行 |
| 跟随比例 | 跟随用户每笔仓位占自身总资产的百分比 |
| 快照 ID | `tg_snapshot.id`，差异同步的幂等键（每个用户每快照只同步一次） |

---

## 4. 用户故事

| 角色 | 用户故事 |
|---|---|
| 管理员 | 作为管理员，我配置一个 Bot 和信号群，批准消息来源，一键暂停全部跟随 |
| 跟随用户 | 作为用户，我订阅信号源、设置跟随比例 10%，主账号开空 ANT 时我按自己资金开对应比例的空单 |
| 跟随用户 | 作为用户，主账号平掉 ANT 后，我持有的那笔跟单持仓也被平掉，但我自己策略开的仓不受影响 |
| 跟随用户 | 作为用户，我先干跑观察差异动作，确认无误后再开启实盘同步 |
| 跟随用户 | 作为用户，快照解析不完整（数量对不上）时不要执行，避免误平我的仓 |

---

## 5. 总体设计

### 5.1 架构

```
[管理员] 配置系统级 Bot + 信号群 + 发送者白名单
                |
                v
[信号源接入层]  Bot API getUpdates（只读最新，启动跳过历史积压）
                |  快照消息文本 + message_id + sender + time
                v
[快照解析层]    SnapshotParserService
                |  目标持仓列表 + 解析完整性校验（持仓数量匹配）
                v
[快照存储]      tg_snapshot（原文 + 解析 JSON，幂等去重）
                |
                v  (广播：遍历所有启用订阅的跟随用户)
[差异引擎]      DiffEngine
                |  目标持仓 vs 该用户 source=TELEGRAM_FOLLOW 的 OPEN 持仓
                |  → OPEN / CLOSE / REVERSE / HOLD
                v
[风控闸口]      VIP · 幂等 · 熔断 · 仓位/杠杆上限 · 余额 · 快照时效
                v
[执行层]        SignalExecutionService（干跑则跳过下单）
                |  开仓: fapi.newOrder → open_positions(source=TELEGRAM_FOLLOW)
                |  平仓: closePosition → PositionCloseService（事务归档）
                v
[回执与审计]    Telegram 回执 + OperationLog + tg_sync_task
```

### 5.2 核心：差异同步规则

对每条快照，逐个跟随用户执行：

| 目标持仓 | 跟随用户跟单持仓 | 动作 | 说明 |
|---|---|---|---|
| 有 | 无 | **OPEN** | 按用户资金比例开同方向仓位 |
| 无 | 有 | **CLOSE** | 平掉该用户该标的的跟单持仓（逐腿） |
| 有（多） | 有（空） | **REVERSE** | 默认先平后开；用户可改为「仅告警，不跟随」 |
| 有（同向） | 有（同向） | **HOLD** | MVP 不调整数量；P1 可按偏差阈值再平衡 |
| 持仓数=0 | 有任意跟单仓 | **CLOSE ALL** | 全平该用户跟单持仓 |

**数量口径（推荐默认）**：
```
目标保证金 = 跟随用户总资产 × 跟随比例(follow_pct)
数量 qty   = 目标保证金 × 用户杠杆 / 快照当前价
杠杆       = 用户配置杠杆，受币种 getMaxLeverage 上限自动降级
```
不采用「镜像主账号持仓量/保证金」，因两者资金规模不同且快照保证金是全仓账户总额、非单笔占用。

### 5.3 集成原则

接入、解析、差异、执行各自独立成 Bean，禁止同类自调用导致事务/代理失效（参考 `PositionCloseService` 拆分原因）。执行层只做编排，下单/落库调用现有服务。

---

## 6. 功能需求

优先级：P0（MVP 必须）/ P1（二期）/ P2（增强）。

### FR-01 信号源接入（P0）

- 管理员配置一个 Bot Token（AES-GCM 加密入库）+ 群 `chat_id` + 发送者白名单。
- **只读最新**：`getUpdates` 维护 `offset`（update_id）；启动时将 offset 设为当前最新值，跳过历史积压；每次处理后推进 offset。
- **快照识别**：仅处理文本含「当前全部持仓」且发送者在白名单的消息；其他消息忽略不计数。
- **多主账号分流**：从消息头提取账号名（如「熬鹰」），按账号名分发到对应的订阅通道，各账号的跟随配置与持仓视图独立。
- **取最新快照**：快照是状态不是事件；短时间内多条快照只处理最新一条，旧快照丢弃（附 `max_age_sec` 时效校验，超时不执行）。
- 连接状态：`CONNECTED / DISCONNECTED / ERROR`，支持测试连接、手动重连、管理员一键暂停。

### FR-02 用户跟随订阅（P0）

- 用户订阅信号源，配置：启用状态、跟随比例 `follow_pct`、杠杆、最大跟单持仓数、允许开仓/平仓/反转、执行模式（干跑/实盘）、冷却秒数。
- **跟随比例默认 5%，上限 20%**；新建订阅预填 5%，用户可在上限内调整。
- 订阅与实盘修改需登录 + VIP + CSRF；Token 前端掩码不回显。
- 一个用户同一时间只订阅一个信号源（MVP）；管理员可强制暂停某用户订阅。
- **多主账号**：按账号名分别订阅，每个 `(user_id, source_id, account_name)` 独立配置与跟单持仓视图。

### FR-03 持仓快照解析（P0）

按第 7 章真实样本解析，提取：
- 消息头：`熬鹰当前全部持仓` → 识别为快照；`持仓数量：N` → 期望持仓数
- 每条持仓：序号、`币种`（如 ANTUSDT）、`方向`（做多/做空）、`持仓量`（8095.24 + 单位 ANT）、`当前价格`（112.57）、`杠杆`（2x）、`开仓均价`（可选记录）
- 忽略字段：强平价、浮动收益、已实现盈亏、总保证金等主账号风控数据（仅原文留档）
- 输出 `parsed_json` 与 `positions_json`

### FR-04 解析完整性与快照时效（P0）

- 解析出的持仓条数必须等于「持仓数量：N」，否则标记 `PARSE_INCOMPLETE`，**不执行任何同步**。
- 消息时间戳距当前超过 `max_age_sec`（默认 300s）→ 标记 `STALE`，不执行。
- 发送者不在白名单 → 直接忽略，不落执行记录。
- 解析失败/不完整 → 告警 + 等待人工确认，不影响已有持仓。

### FR-05 差异计算与同步（P0）

- 按第 5.2 节规则生成差异动作列表。
- 每个动作独立过闸口；一个动作失败不影响其他动作。
- 平仓只针对 `source=TELEGRAM_FOLLOW` 的持仓；Hedge 模式逐腿平（对应 H8）。
- 快照幂等：同一 `snapshot_id` 对同一用户只执行一次；重试需显式操作并留痕。

### FR-06 开仓执行（P0）

- 干跑：生成 `DRY_RUN` 动作记录（含计划数量/方向/杠杆），不下单。
- 实盘：过闸口后 `fapi.setLeverage` → `fapi.newOrder`，成功写 `open_positions`（`source=TELEGRAM_FOLLOW`；`strategy` 因字段为 `CHAR(1)` 写 `'T'`），失败记 `FAILED` + 告警。
- 数量按 5.2 节口径计算；杠杆超币种上限自动降级。

### FR-07 平仓执行（P0）

- 过闸口后 `fapi.closePosition(...)`，确认成交后调用 `PositionCloseService.closePositionRecord(...)` 保证原子归档。
- 未确认成交前不得写 CLOSED；异常状态由对账任务补偿。
- 目标持仓已不存在（用户手动平过）→ 记 `SKIPPED`，不重复下单。

### FR-08 风控闸口（P0）

按顺序校验，任一失败终止该动作并记录规则编号与原因：

1. 用户订阅启用 & VIP 有效 & 未被管理员暂停
2. 快照来自白名单源/发送者 & 未超时 & 解析完整
3. 幂等：`(snapshot_id, user_id)` 未处理过
4. 三级熔断（日 5% / 周 10% / 回撤 20%）
5. 跟单持仓数 < 用户配置上限（≤ 系统上限 15）
6. 本笔目标保证金 ≤ 用户总资产 × 跟随比例上限
7. 杠杆 ≤ 用户配置上限 & 币种最大杠杆
8. 标的有效且不在 `ExcludedSymbol`
9. 可用余额充足
10. 冷却：距上次同步 ≥ 配置秒数
11. 动作类型在用户允许范围（开/平/反转）

### FR-09 状态机与幂等（P0）

- 快照状态：`RECEIVED → PARSED / PARSE_INCOMPLETE / STALE / IGNORED`
- 同步任务状态：`PENDING → VALIDATED → SUBMITTED → FILLED / REJECTED / SKIPPED / DRY_RUN / FAILED`
- 状态单向迁移；重试生成新任务记录但关联同一 `snapshot_id`。

### FR-10 通知与审计（P0/P1）

- P0：同步结果以 **Telegram Bot 私聊用户**回执（不回原群，避免向群内暴露他人跟单情况；可配置开关），含标的、动作、数量、结果/拒绝原因。
- P0：所有动作写入 `OperationLog`，含 `user_id`、`snapshot_id`、决策原因、订单号。
- P1：告警（连接断开、解析失败、下单失败、熔断触发）推送用户/管理员。

### FR-11 管理前端（P0）

新增菜单「信号跟单」（**MVP 三页**）：
1. **信号源配置**（管理员）：Bot 配置、群、发送者白名单、连接状态、测试、全局暂停。
2. **我的跟随**（用户）：订阅开关、跟随比例（预填 5%/上限 20%）、杠杆、允许动作、干跑/实盘切换；按账号名分页展示多个跟随通道。
3. **快照与同步日志**：原文、解析结果、差异动作、状态、拒绝原因、关联订单，筛选分页。
4. **统计**（P1）：信号数、同步成功率、拒绝原因分布、跟单盈亏（按 `source=TELEGRAM_FOLLOW`）。

路由新增 `/signal-follow`，接入 `MainLayout` 与权限守卫。

### FR-12 干跑与灰度（P0）

新建订阅默认干跑；开启实盘需 VIP + 二次确认 + 审计日志。管理员全局急停只影响跟单模块，不影响策略 A–H。

---

## 7. 消息协议与解析规范

### 7.1 真实样本（解析基准）

```
熬鹰当前全部持仓
持仓数量：1
1. 币种：ANTUSDT 永续 | 全仓 | 2x
方向：做空 🟥
持仓量：8095.24 ANT
开仓均价：109.63 USDT
当前价格：112.57 USDT
标记价格：112.57 USDT
保证金：455623.22 USDT (全仓)
实际杠杆：1.94x
强平价格：163.58 USDT
浮动收益：-23730.30 USDT (-5.21%)
已实现盈亏：0.00 USDT
总保证金：455623.22 USDT
总浮动收益：-23730.30 USDT
总已实现盈亏：0.00 USDT
更新时间：2026-12-03 09:55:28 UTC+8
```

### 7.2 解析规则

| 消息字段 | 提取 | 用途 |
|---|---|---|
| 首行 `熬鹰当前全部持仓` | 快照标志 + 主账号名 | 识别消息类型；主账号名可作多信号源区分 |
| `持仓数量：N` | 期望条数 N | 完整性校验 |
| `N. 币种：SYM 永续 \| 全仓 \| 2x` | symbol、杠杆 | 目标标的；杠杆仅记录，跟随用户用自己的 |
| `方向：做空/做多` | direction = SHORT/LONG | 目标方向 |
| `持仓量：8095.24 ANT` | qty + 单位 | 仅记录/展示，**不照搬** |
| `当前价格：112.57 USDT` | currentPrice | 计算跟随数量的分母 |
| `开仓均价：109.63 USDT` | entryPrice | 仅记录 |
| `更新时间：... UTC+8` | messageTime | 时效校验 |
| 强平价/盈亏/总保证金等 | 不提取 | 主账号数据，仅原文留档 |

### 7.3 解析结果结构

```json
{
  "account": "熬鹰",
  "expected_count": 1,
  "message_time": "2026-12-03T09:55:28+08:00",
  "positions": [
    {
      "index": 1,
      "symbol": "ANTUSDT",
      "contract_type": "PERPETUAL",
      "direction": "SHORT",
      "qty": 8095.24,
      "qty_unit": "ANT",
      "entry_price": 109.63,
      "current_price": 112.57,
      "leverage": 2
    }
  ],
  "parse_ok": true
}
```

### 7.4 校验规则

- `positions.length == expected_count`，否则 `PARSE_INCOMPLETE` 不执行。
- `message_time` 在 `max_age_sec` 内，否则 `STALE` 不执行。
- `symbol` 必须是有效币安 U 本位交易对；无效则跳过该条并告警。
- 无持仓快照（`持仓数量：0`）→ 对该用户执行 `CLOSE ALL`（仅跟单持仓）。

---

## 8. 数据模型（新增表）

| 表 | 关键字段 | 说明 |
|---|---|---|
| `tg_signal_source` | id, bot_token_enc, chat_id, chat_title, sender_whitelist(JSON), account_name, enabled, status, last_update_id, paused, created_at, updated_at | 系统级唯一信号源；Token 加密 |
| `tg_follow_config` | id, user_id, source_id, account_name, enabled, follow_pct, leverage, max_positions, allow_open, allow_close, allow_reverse, cooldown_sec, max_age_sec, execution_mode(DRY/LIVE), created_at, updated_at | 用户跟随配置；`(user_id, source_id, account_name)` 唯一，支持多主账号分别订阅 |
| `tg_snapshot` | id, source_id, message_id, sender, account_name, raw_text, parsed_json, positions_json, expected_count, parse_status, message_time, received_at | `(source_id, message_id)` 唯一 |
| `tg_sync_task` | id, snapshot_id, user_id, action(OPEN/CLOSE/REVERSE/HOLD/CLOSE_ALL), symbol, direction, plan_qty, leverage, client_order_id, exchange_order_id, status, reject_rule, reject_reason, created_at | 差异动作与执行记录 |

**`open_positions` 变更**：新增 `source` 字段（`STRATEGY` / `MANUAL` / `TELEGRAM_FOLLOW`，默认 `STRATEGY`）；`strategy` 为 `CHAR(1)`，跟单仓写 `'T'`，来源识别以 `source` 为准。`schema.sql` 与迁移脚本同步补齐。

---

## 9. 接口设计（草案）

### 9.1 REST API

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| POST | `/api/tg/source` | 管理员 | 保存信号源配置（Token 加密） |
| GET | `/api/tg/source` | 管理员 | 查看（Token 掩码） |
| POST | `/api/tg/source/test` | 管理员 | 测试连接与群权限 |
| POST | `/api/tg/source/pause` | 管理员 | 全局暂停/恢复 |
| GET | `/api/tg/sources` | 用户 | 可订阅的信号源列表 |
| POST | `/api/tg/follow` | 用户+VIP | 订阅/更新跟随配置 |
| POST | `/api/tg/follow/toggle` | 用户+VIP | 启用/停用跟随 |
| GET | `/api/tg/follow` | 用户 | 我的跟随配置 |
| GET | `/api/tg/snapshots` | 用户 | 快照列表（含解析结果） |
| GET | `/api/tg/sync-tasks` | 用户 | 同步任务日志（分页/筛选） |
| POST | `/api/tg/sync-tasks/{id}/retry` | 用户+VIP | 手动重试失败动作 |
| GET | `/api/tg/stats` | 用户 | 跟随统计 |

所有接口沿用 session 鉴权、CSRF、`getCurrentUser(session)`；资金相关接口加 `checkVip` 与审计。

### 9.2 内部服务接口

- `TelegramSourceService`：连接、`getUpdates`、offset 推进、快照识别、落库。
- `SnapshotParserService.parse(String raw) -> ParsedSnapshot`：纯函数，便于单测。
- `DiffEngine.buildActions(Long userId, ParsedSnapshot snap, TgFollowConfig cfg) -> List<SyncAction>`。
- `SignalRuleEngine.validate(Long userId, SyncAction a, TgFollowConfig cfg) -> ValidationResult`。
- `SignalExecutionService.execute(Long userId, SyncAction a, ValidationResult vr) -> ExecutionResult`。

---

## 10. 关键流程

### 10.1 快照接收

```
getUpdates(offset) -> 跳过历史 -> 过滤白名单发送者 + "当前全部持仓"
 -> 只取最新快照 -> 写 tg_snapshot(raw, parsed_json) -> 广播给订阅用户
```

### 10.2 差异同步（核心）

```
对每个订阅用户:
  ParsedSnapshot 目标持仓
  vs  open_positions where user_id=? and source=TELEGRAM_FOLLOW and status=OPEN
  -> 生成动作: OPEN / CLOSE / REVERSE / HOLD / CLOSE_ALL
  -> 每个动作独立过闸口（FR-08）
  -> 干跑? 记 DRY_RUN : 执行下单
  -> 写 tg_sync_task + OperationLog -> 回执
```

### 10.3 开仓

```
闸门通过 -> 目标保证金=用户总资产×follow_pct -> qty=保证金×杠杆/现价
 -> setLeverage(超上限降级) -> fapi.newOrder(posSide 按用户 isHedge)
 -> open_positions(source=TELEGRAM_FOLLOW) -> tg_sync_task(FILLED)
```

### 10.4 平仓

```
闸门通过 -> 定位 source=TELEGRAM_FOLLOW 的 OPEN 持仓（逐腿）
 -> fapi.closePosition -> 确认成交
 -> PositionCloseService.closePositionRecord（事务归档/统计）
 -> tg_sync_task(FILLED)
```

### 10.5 异常

| 场景 | 处理 |
|---|---|
| 解析不完整 / 过期 | 标记 PARSE_INCOMPLETE / STALE，不执行任何同步，告警 |
| 快照无持仓 | 对该用户跟单持仓 CLOSE ALL |
| 目标已手工平掉 | SKIPPED，不重复下单 |
| 下单失败 | 有限重试 2 次，仍失败告警，不重复开仓 |
| 熔断期间 | 全部动作拒绝，记录熔断原因 |
| VIP 过期 | 实盘订阅自动降级为干跑，通知用户 |
| Bot 失效 / 被移群 | 状态 ERROR，暂停该源，告警 |

---

## 11. 非功能需求

| 类别 | 要求 |
|---|---|
| 性能 | 快照到达 → 全部订阅用户动作发出 P95 ≤ 5s；用户数增长时并行处理但单用户动作串行 |
| 可靠性 | 快照至少一次入库 + 幂等；异常状态可对账补偿；连接断开自动重连 |
| 安全 | Bot Token AES-GCM 加密且不回前端、不入日志；币安 API 关闭提币 + IP 白名单；HTTPS |
| 隔离 | 所有查询带 `user_id`；普通用户只能看自己的订阅/日志；管理员操作留痕 |
| 可观测 | 指标：快照数、解析成功率、同步成功率、拒绝原因分布；告警：断连、解析失败、下单失败 |
| 兼容 | 与策略 A–H 并行；持仓来源可区分；不影响现有前端页面与路由 |

---

## 12. 安全设计（专项）

外部不可信文本 → 自动资金操作，风险高于现有系统，须重点约束：

1. **来源信任**：只处理系统级白名单群 + 白名单发送者的快照；主账号名变更需重新确认。
2. **状态完整性优先**：解析条数与「持仓数量」不符时一律不执行——宁可不同步，不可误平。
3. **资金隔离**：绝不照搬快照中的保证金、持仓量、杠杆、盈亏；全部按跟随用户自身资产与配置重算。
4. **持仓边界**：跟单模块仅可操作 `source=TELEGRAM_FOLLOW` 的持仓；数据库层加条件约束，代码层双重校验，禁止误碰策略/手动持仓。
5. **凭据**：Bot Token 用 `CryptoUtil` 加密；禁止出现在日志、异常信息、前端响应。
6. **默认最小权限**：新建订阅默认干跑 + 低跟随比例；实盘需 VIP + 二次确认 + 审计。
7. **滥用防护**：快照幂等 + 冷却 + 时效校验；一条快照对每个用户最多产生一次同步。
8. **指令边界**：消息只能触发开/平仓，不能触发提币、改 API Key、解除熔断等管理操作。
9. **上线前置**：C1–C5、H4、H6、H8 必须完成，否则不开启实盘。

---

## 13. 异常与边界场景

| 场景 | 处理 |
|---|---|
| 快照里多个持仓 | 逐条解析，逐条生成动作，逐条过闸口 |
| 持仓数量为 0 | 对该用户跟单持仓 CLOSE ALL |
| 发送者不在白名单 | 忽略，不落执行记录 |
| 群内普通聊天消息 | 不含「当前全部持仓」→ 忽略 |
| 快照反复刷新（价格变动） | 只取最新；同向持仓 HOLD，不因价格变动重复开仓 |
| 主账号加仓/减仓 | MVP 不微调数量（HOLD）；P1 按偏差阈值再平衡 |
| 用户自己策略持仓 | `source != TELEGRAM_FOLLOW`，跟单模块绝不触碰 |
| 标的不在白名单/被排除 | 跳过该条并告警 |
| 快照时间过旧 | STALE，不执行 |
| 交易所维护/超时 | 有限重试，不重复建仓 |
| 管理员急停 | 暂停所有同步，已有持仓不动，不自动平仓 |

---

## 14. 测试与验收

| 层级 | 要点 |
|---|---|
| 单元测试 | 用第 7 章真实样本解析；缺字段、多持仓、数量为 0、噪音消息、时效边界；差异表 5 种组合；数量口径计算 |
| 集成测试 | 干跑端到端、实盘小仓位、快照广播多用户、幂等重放、只平跟单仓、Hedge 逐腿、事务回滚 |
| 安全测试 | 越权访问他人配置/日志、Token 泄露检查、SQL 注入、CSRF、误平策略仓、照搬主账号金额检查 |
| 验收场景 | Given 用户订阅并设 10% 跟随 / When 快照显示主账号开空 ANT / Then 用户按自身资产 10% 开空 ANT 且 `source=TELEGRAM_FOLLOW`，日志可回溯到 message_id |

---

## 15. 里程碑与优先级

| 阶段 | 范围 | 交付 |
|---|---|---|
| M0 前置 | 修复代码审查 P0/P1 资金相关项 | 满足 2.2 节前置条件 |
| M1 MVP | FR-01~FR-09、FR-11、FR-12：系统级 Bot、快照解析、差异同步、干跑、闸口、前端、急停 | 干跑验证 + 小流量实盘灰度 |
| M2 | FR-10 告警、Hedge 逐腿、对账补偿、人工重试、CLOSE ALL | 稳定实盘 |
| M3 | 数量再平衡、多信号源、统计看板、多主账号区分 | 体验与覆盖增强 |

---

## 16. 风险

| 风险 | 影响 | 缓解 |
|---|---|---|
| 快照解析错误导致误平 | 资金损失 | 完整性校验 + 只平跟单仓 + 干跑灰度 + 人工确认 |
| 照搬主账号金额 | 仓位失控 | 强制按用户资产重算，属性隔离测试 |
| 快照延迟/过期 | 跟不上行情 | 时效校验 + 只取最新 + 告警 |
| 多用户广播性能 | 延迟 | 并行用户、串行单用户动作、限流 |
| 原有安全问题未修复 | 自动执行放大损失 | M0 前置强制 |
| 合规（群消息、ToS） | 账号/合规风险 | 仅 Bot API，用户自行确认来源合法性 |

---

## 17. 评审确认记录（v1.2 定稿）

以下 7 项已于 2026-12-03 按建议确认，无遗留待定项：

| # | 事项 | 定稿 |
|---|---|---|
| 1 | 跟随比例 | 默认 5%，上限 20% |
| 2 | 多主账号 | 按账号名分别订阅，独立跟随配置与持仓视图 |
| 3 | 反转策略 | 默认先平后开（REVERSE），用户可改为仅告警 |
| 4 | 数量再平衡 | MVP 同向 HOLD 不调数量；P1 按偏差阈值再平衡 |
| 5 | 快照时效 | 默认 300 秒 |
| 6 | 回执方式 | Bot 私聊用户，不回原群 |
| 7 | 前端范围 | MVP 三页（信号源配置 / 我的跟随 / 日志），统计 P1 |

> 需求已定稿，可进入技术方案设计与编码阶段。M0 前置项（代码审查 C1–C5/H4/H6/H8）仍为实盘上线的硬性依赖。
