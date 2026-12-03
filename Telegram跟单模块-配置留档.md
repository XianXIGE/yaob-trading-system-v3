# Telegram 持仓快照跟单模块 — 配置交付与留档

> 版本：v3.14.0　交付日期：2026-12-03
> 适用系统：妖币交易系统 V3（Spring Boot 3.3.2 / Java 21 / MySQL 8.0 / Vue3）
> 配套文档：`Telegram信号交易模块需求规格说明书.md`（v1.2）、`Telegram持仓快照跟单模块-技术方案.md`、`部署手册.md`
> 本文用途：记录「哪些配置已自动完成、值放在哪、怎么验收、怎么启用、怎么回滚」，供离线留档与交接。

---

## 0. 一句话结论

Telegram 跟单模块的**代码、数据库结构、部署编排、环境变量、上线自检脚本已全部配置到位并接入一键部署**；
部署后模块默认**关闭**（`TG_ENABLED=false`），管理员在后台提交 Bot Token 与群 chat_id、测试连接通过后，
把 `TG_ENABLED` 改为 `true` 重启后端即开始工作。

**唯一不能由程序代替的**：BotFather 建 Bot、把 Bot 拉进信号群、提交真实 Token 与白名单、M0 安全项人工确认（见第 7 节）。

---

## 1. 本次自动完成的配置（无需再手工改文件）

| # | 配置项 | 落地位置 | 说明 |
|---|---|---|---|
| 1 | 4 张跟单表 + 隔离列 | `db-init/04_tg_follow.sql` | `tg_signal_source` / `tg_follow_config` / `tg_snapshot` / `tg_sync_task`，加 `open_positions.source` 与 `idx_user_source_status`。全脚本幂等 |
| 2 | initdb 自动执行 | `docker-compose.prod.yml`（mysql.volumes） | 新库首次启动按 `01-schema → 02_migration → 03_admin → 04_tg_follow` 顺序执行 |
| 3 | 既有数据卷升级 | `deploy.sh` 第 7 步 | 健康检查后用 `--default-character-set=utf8mb4` 再跑一次 04，幂等无副作用 |
| 4 | 部署校验扩容 | `deploy.sh` 第 7 步 | 表数量断言 9 → **13**；新增 4 张 `tg_*` 存在性、`open_positions.source` 列、管理员口令占位符是否已替换 |
| 5 | 管理员口令兜底 | `.env.production` / compose | 新增 `ADMIN_PASSWORD`（≥12 位）。仅当 `password_hash` 仍是占位符 `__SET_BY_ADMIN_PASSWORD_ENV__` 时由 `AdminBootstrap` 注入，**绝不覆盖已改过的口令** |
| 6 | 模块总开关 | `.env.production` / compose | `TG_ENABLED=false`（默认关）、`TG_PROXY=`（默认直连）、`TG_API_BASE`（可换自建反代） |
| 7 | 镜像版本标记 | `docker-compose.prod.yml` | backend `3.13.0 → 3.14.0`；web `3.8.1 → 3.9.0` |
| 8 | 上线自检 | `verify-tg.sh`（新增） | 只读检查容器、表、索引、Token 是否密文、同步记录、模块开关，输出 `通过 N / 失败 M` |
| 9 | 凭据不变 | `.env.production` + `凭据保管-勿外传.txt` | DB / Redis / 加密密钥沿用原值，本次未轮换（轮换需停机，列入 M0 人工项） |

**数据库密码、Redis 密码、`YAOB_ENCRYPTION_KEY` 一旦改动，历史加密数据（含已入库的 Bot Token、币安密钥）将无法解密**，因此本次刻意保持不变。`YAOB_ENCRYPTION_KEY` 必须与旧环境一致或首次全新使用，不要随意重生成。

---

## 2. 部署（3 条命令）

```bash
# ① 上传整个 yaob-deploy 目录到服务器（保持 LF 行尾）
scp -r yaob-deploy root@<server>:/opt/yaob-deploy

# ② 修正行尾与执行权限（Windows 上传必做）
sed -i 's/\r$//' /opt/yaob-deploy/*.sh && chmod +x /opt/yaob-deploy/*.sh

# ③ 一键部署（自动探测代理、拉代码、构建、启动、校验、签证书）
cd /opt/yaob-deploy && bash deploy.sh
```

部署结束时终端会打印：

```
表数量: 13（应为 13：schema 7 张 + market_data/backtest_results + tg_* 4 张）
  [OK] tg_signal_source / tg_follow_config / tg_snapshot / tg_sync_task
  [OK] open_positions.source（跟单仓隔离列）
  [OK] 管理员口令占位符已替换
```

部署后跑一次专项自检：

```bash
bash /opt/yaob-deploy/verify-tg.sh
```

---

## 3. 启用跟单：先选一条取消息模式

### 3.0 判断依据：这个群是不是你自己的？

| 你能做到 | 用哪种模式 | 取消息方式 |
|---|---|---|
| 能把 Bot 拉进群并设为管理员 | **bot** | 后端自己调 Bot API `getUpdates` 长轮询 |
| 只是群成员，发不出消息 | **mtproto** | `tg-ingest` 用你的账号被动监听 |

> **当前部署按 mtproto 配置。** 目标群 `t.me/c/2568478710/926111` 是私有超级群/频道
> （`/c/` 前缀专用于无公开用户名的私有 chat），chat_id = `-1002568478710`。
> 群不归自己所有、拿不到管理员权限，Bot 加不进去，因此 Bot API 这条路走不通。

### 3.1 模式 B：MTProto 采集器（当前采用）

**前提**：你的账号是该群成员，能正常收到新消息。不需要管理员权限，也不需要发消息权限。

> **网络前提（本机已实测）**：这台服务器无法直连 Telegram 数据中心——`149.154.167.51`、
> `149.154.175.50`、`149.154.167.91`、`91.108.56.130` 的 443 端口全部超时，
> 且 `api.telegram.org` 的 DNS 被污染成 Facebook 的网段。
> 因此采集器必须走宿主机代理，`.env` 里已设 `TG_PROXY=http://host.docker.internal:10809`，
> 实测该代理对 Telegram DC 返回 `200 Connection established`（CONNECT 隧道可用）。

**第 1 步：申请 api_id / api_hash**

1. 浏览器打开 https://my.telegram.org ，用你的 Telegram 账号登录（验证码发到 Telegram App，不是短信）
2. 点 **API development tools**
3. App title 填 `yaob-reader`，Short name 填 `yaobreader`，URL 留空，Platform 选 **Other**
4. 记下 `App api_id`（数字）和 `App api_hash`（32 位）

**第 2 步：登录生成 session（只做一次，交互式）**

```bash
cd /opt/yaob-trading-system-v3
docker build -t yaob-tg-ingest:1.0.0 tg-ingest
docker run --rm -it \
  --add-host=host.docker.internal:host-gateway \
  -e TG_API_ID=你的api_id \
  -e TG_API_HASH=你的api_hash \
  -e TG_PROXY=http://host.docker.internal:10809 \
  yaob-tg-ingest:1.0.0 python login.py
```

按提示输入手机号（含国家码，如 `+8613800138000`）、Telegram 收到的 5 位验证码、
两步验证密码（如果开启了）。最后会打印一整行 `TG_SESSION='1BVts...'`。

> 这一步只能你本人完成。session 等同于账号登录凭证，写进 `.env` 后不要外传、不要进 git。

**第 3 步：写入 `.env`**

```bash
cd /opt/yaob-trading-system-v3
sed -i 's|^TG_API_ID=.*|TG_API_ID=你的api_id|' .env
sed -i 's|^TG_API_HASH=.*|TG_API_HASH=你的api_hash|' .env
python3 write_session.py
```

`write_session.py` 由部署包提供，运行后按提示粘贴 `login.py` 打印的 session 即可，
它会用引号整体写入 `TG_SESSION`，避免 session 内的特殊字符被 shell 或 sed 破坏。

**第 4 步：启动采集器**

```bash
cd /opt/yaob-trading-system-v3
docker compose -f docker-compose.prod.yml --profile mtproto up -d tg-ingest
docker logs -f yaob-tg-ingest
```

日志出现 `logged in: id=... username=...` 与 `watching chat -100...` 即正常；
`docker ps` 里状态应为 `healthy`（心跳文件 3 分钟内更新）。

**第 5 步：后台配信号源**

「Telegram 跟单 / 信号源配置」：

| 字段 | 填什么 | 注意 |
|---|---|---|
| Bot Token | **留空** | mtproto 模式不用 Bot |
| 群 chat_id | `-1002568478710` | 必须与 `.env` 的 `TG_CHAT_ID` 一致，否则投递被拒 |
| 群名称 | 任意，便于识别 | 仅展示 |
| 发送者白名单 | 允许触发的 username 或用户 ID | **空名单会拒绝所有消息** |
| 账号名 | 默认 `熬鹰` | 须与消息头账号名一致 |

**第 6 步：先 DRY，再开总开关**

```bash
sed -i 's/^TG_ENABLED=.*/TG_ENABLED=true/' /opt/yaob-trading-system-v3/.env
cd /opt/yaob-trading-system-v3 && docker compose -f docker-compose.prod.yml up -d backend
```

跟随用户先选 `DRY`，等群里来一条快照，核对「跟单日志」里的币对、方向、数量与原文一致，再切 `LIVE`。

### 3.2 模式 A：Bot API（群是你自己的）

1. `@BotFather` → `/newbot` 拿 Token → `/setprivacy` **Disable** → 拉进群并设为管理员
2. 浏览器开 `https://api.telegram.org/bot<Token>/getUpdates`，取 `message.chat.id`（负数）
3. `.env` 改 `TG_MODE=bot`，重启 backend
4. 后台信号源填 Token + chat_id + 白名单，点「测试连接」，状态变 `CONNECTED`
5. `.env` 开 `TG_ENABLED=true`，重启 backend

### 3.3 两种模式对照

| | bot | mtproto |
|---|---|---|
| 前提 | 群管理权限，能把 Bot 拉进群 | 只是群成员 |
| 谁在取消息 | 后端自己长轮询 | `tg-ingest` 容器 |
| 需要什么凭据 | Bot Token | api_id + api_hash + session |
| 消息延迟 | 长轮询 1–3 秒 | 推送，通常 <1 秒 |
| 账号风险 | 无 | 有（只读、低频可控，但不为零） |
| 下游处理 | 解析 / 白名单 / 幂等 / 差异 / 闸口 / 执行 | 完全相同 |


---

## 4. 关键参数与默认值

配置在 `yaob-backend/src/main/resources/application-tg.yml`，全部可用环境变量覆盖：

| 参数 | 环境变量 | 默认 | 含义 |
|---|---|---|---|
| `tg.enabled` | `TG_ENABLED` | `false` | 总开关；false 时不长轮询，后台接口仍可配置 |
| `tg.api-base` | `TG_API_BASE` | 官方地址 | 自建反代时替换 |
| `tg.proxy` | `TG_PROXY` | 空（直连） | 支持 `http://` 代理 |
| `tg.poll-timeout-sec` | `TG_POLL_TIMEOUT_SEC` | 10 | 长轮询超时 |
| `tg.poll-idle-ms` | `TG_POLL_IDLE_MS` | 500 | 空轮询间隔 |
| `tg.max-age-sec` | `TG_SNAPSHOT_MAX_AGE_SEC` | 300 | 快照超过 5 分钟判 `STALE`，只留痕不执行 |
| `tg.cooldown-sec` | `TG_SYNC_COOLDOWN_SEC` | 60 | 同一用户两次执行最小间隔 |
| `tg.follow-pct-default` | `TG_FOLLOW_PCT_DEFAULT` | 5 | 跟随比例默认值（%） |
| `tg.follow-pct-max` | `TG_FOLLOW_PCT_MAX` | 20 | 跟随比例硬上限（%） |
| `tg.max-positions` | `TG_MAX_POSITIONS` | 3 | 跟单持仓数上限（库内硬上限 15） |
| `tg.scan-keyword` | `TG_SCAN_KEYWORD` | `当前全部持仓` | 只处理含该关键词的消息 |

**数量不照搬主账号**：按跟随用户总资产 × 跟随比例重新计算下单量，主账号的 8095.24 张不会原样复制。

---

## 5. 安全与资金边界（已生效，不要随意放松）

| 边界 | 行为 |
|---|---|
| 模块默认关闭 | `TG_ENABLED=false`，不建连接、不拉消息 |
| 执行默认 DRY | `tg_follow_config.execution_mode` 默认 `DRY`，只算单不下单 |
| LIVE 双闸 | 需 VIP + 二次确认；后端 LIVE 分支在 M0 验收签字前只写 `FAILED`，不真实下单 |
| 只动跟单仓 | 平仓查询恒带 `source='TELEGRAM_FOLLOW'`，绝不误平策略 A–H / 手动仓 |
| 三层幂等 | `tg_snapshot.uk_source_message` + `tg_sync_task.uk_idem` + 内存 `IdempotencyGuard`，重复消息不重复下单 |
| Token 加密 | `CryptoUtil` AES-GCM，`Base64(iv):Base64(ct+tag)`；库内出现非该形态即视为泄露 |
| 白名单空拒绝 | `sender_whitelist` 为空时拒绝所有消息，避免误触发 |
| 全局急停 | `tg_signal_source.paused=1` 停止执行（不自动平仓，仓位保持原状） |

**当前不可用于实盘的前提**：M0 的 11 项人工安全项尚未验收签字（轮换管理员/DB/Redis 口令与币安密钥、关闭提币权限 + IP 白名单、清理 git 历史旧凭据等）。在签字前，`LIVE` 模式不会真实下单。

---

## 6. 验收

```bash
# 一键自检（推荐）
bash /opt/yaob-deploy/verify-tg.sh
```

期望关键行：

```
[OK] tg_signal_source 存在 … tg_sync_task 存在
[OK] open_positions.source 存在
[OK] tg_snapshot.uk_source_message 幂等唯一键存在
[OK] Bot Token 为加密存储（未发现明文）
[OK] 存在启用且未急停的信号源
```

手工抽查：

```bash
RP=$(grep '^DB_ROOT_PASSWORD=' /opt/yaob-trading-system-v3/.env | cut -d= -f2-)
# 1) 最近的快照解析结果
docker exec yaob-mysql mysql --default-character-set=utf8mb4 -uroot -p"$RP" -e \
 "SELECT id,message_time,parse_status,expected_count FROM yaob_v3.tg_snapshot ORDER BY id DESC LIMIT 5;"
# 2) 差异动作与执行状态（DRY 下应停在 PENDING/SUCCESS 且无 exchange_order_id）
docker exec yaob-mysql mysql --default-character-set=utf8mb4 -uroot -p"$RP" -e \
 "SELECT id,action,symbol,direction,plan_qty,status,reject_rule FROM yaob_v3.tg_sync_task ORDER BY id DESC LIMIT 10;"
# 3) 确认没有明文 Token 落库
docker exec yaob-mysql mysql --default-character-set=utf8mb4 -uroot -p"$RP" -e \
 "SELECT id,LEFT(bot_token_enc,12) AS head,enabled,status FROM yaob_v3.tg_signal_source;"
```

后台页面：`/yaob/` → 信号源配置（管理员）、我的跟单（用户）、跟单日志（按 `tg_sync_task` 过滤）。

---

## 7. 仍需人工完成（清单）

| # | 事项 | 为什么程序不能代替 |
|---|---|---|
| 1 | BotFather 建 Bot、`/setprivacy` 关隐私、拉群 | 需要 Telegram 账号操作 |
| 2 | 提交真实 Token / chat_id / 白名单 | 属敏感凭据，不入仓库、不入文档 |
| 3 | 首次登录改管理员口令 | 初始口令在 `凭据保管-勿外传.txt` |
| 4 | 轮换 DB / Redis 口令、币安 API Key | 需停机窗口，改后要同步 `.env` 与交易所白名单 |
| 5 | 关闭币安提币权限 + IP 白名单 | 交易所后台操作 |
| 6 | 清理 git 历史中的旧凭据 | 需 `filter-repo` 重写历史 |
| 7 | M0 验收签字后开 LIVE | 资金安全红线 |
| 8 | 服务器若不能直连 Telegram，配 `TG_PROXY` | 取决于机房网络 |

---

## 8. 回滚

```bash
# ① 只关跟单（推荐，最小影响）
sed -i 's/^TG_ENABLED=.*/TG_ENABLED=false/' /opt/yaob-trading-system-v3/.env
cd /opt/yaob-trading-system-v3 && docker compose -f docker-compose.prod.yml up -d backend

# ② 回退整个版本
bash /opt/yaob-deploy/rollback.sh

# ③ 表结构不必回退
#    tg_* 4 张表与 open_positions.source 对旧代码无副作用（旧代码不查这些对象），
#    保留可留存审计数据；如确需清理，见 db-init/04 中的对象清单手工 DROP。
```

> 回滚代码后 `open_positions` 中 `source='TELEGRAM_FOLLOW'` 的持仓**不会自动消失**，需先在页面手动平掉，再回退，避免出现「无人管理的仓位」。

---

## 9. 变更记录

| 日期 | 版本 | 变更 |
|---|---|---|
| 2026-12-03 | v3.14.0 | 新增 Telegram 持仓快照跟单模块（解析/差异/闸口/执行/前端三页/13 接口）；`db-init/04_tg_follow.sql`；compose 增加 TG_* 与 ADMIN_PASSWORD；deploy.sh 校验扩到 13 表 + source 列 + 占位符检查；新增 `verify-tg.sh` |
| 2026-12-03 | — | 门禁：后端 `mvn test` 84/84 全绿；前端 Vite build + `vue-tsc` 零错误；干净库迁移 13 表全通过 |
| 2026-12-03 | — | **已上线生产**：代码推送 GitHub 并部署至 `150.158.91.2`，见第 10 节 |
| 2026-12-03 | v3.15.0 | 新增 **MTProto 采集模式**：`tg-ingest` 容器（Telethon 只读）、`/api/internal/tg/ingest` 接收接口、`TG_MODE=bot / mtproto` 开关、`TG_INGEST_TOKEN`、`write_session.py`；nginx 屏蔽 `/api/internal/`；`verify-tg.sh` 增加第 7 节 |

---

## 10. 本次上线实录（2026-12-03）

### 10.1 结果

| 项 | 结果 |
|---|---|
| 访问地址 | **https://jarvis-wx.cloud/yaob/**（HTTP 200，证书沿用 Let's Encrypt，2027-02-28 到期） |
| 主机 | `150.158.91.2`（VM-0-16-ubuntu），部署目录 `/opt/yaob-trading-system-v3` |
| 镜像 | backend `yaob-backend:3.14.0`、web `yaob-trading-system-v3-web:3.9.0` |
| 数据库 | **13 张表**（含 4 张 `tg_*`）、`open_positions.source`、`idx_user_source_status`、`uk_source_message` 全部就位 |
| 管理员 | `XJarvis` 登录 200；schema 占位符已被 03_admin.sql 替换 |
| 接口 | `/api/dashboard` 200（扫描器在跑）、`/api/tg/health` 200 → `enabled=false, pollerRunning=false` |
| 自检 | `verify-tg.sh` **通过 13 / 失败 0** |
| 模块状态 | `TG_ENABLED=false`，等待第 3 节的人工 5 步 |

### 10.2 代码提交（GitHub `XianXIGE/yaob-trading-system-v3` master）

```
8814e50 fix(tg): SnapshotParserService 补 @Service，修复轮询服务构造注入失败
9706643 fix(tg): @MapperScan 补 com.yaob.telegram.mapper，修复 tg Mapper 未被扫描
9808d22 fix(merge): BacktestRunner 保留 C5-2 止盈止损纯函数；TradeHistory 保留 ECharts 类型标注
5f3d74f fix(merge): TradeEngineService/SimTradeService 三方合并，同时保留 v3.15 与 C5
6676751 feat(tg): v3.14 Telegram 持仓快照跟单 + M0 前置安全加固
57c4a97 (基线) 参数变更留痕 + 极端值二次确认 + 组合层敞口 + 凭据失败可见
```

**关键取舍**：本地评审目录的代码基线早于远端 master（远端多出 12-01 的「参数防呆 / 参数留痕 / 组合层敞口」5 个提交）。若直接推送会把这批改动回退成旧值（A 策略 tp 800→300、C 策略 drop 96→8、E 策略 -86→-20 等）。因此改为**以远端为基线、只叠加 Telegram 与 M0 改动**，重叠文件用三方合并保留双方逻辑。

### 10.3 部署中暴露并修复的 3 个问题

| # | 现象 | 根因 | 修复 |
|---|---|---|---|
| 1 | 镜像构建失败：`C5FundSafetyTest` 找不到 `isSingleRiskExceeded / calcMaxSingleRisk / MIN_RISK_FLOOR_USDT / SIGNAL_PRIORITY_DESC / shouldClosePosition` | C5 资金安全改造只在本地评审版，远端没有 | `git merge-file` 三方合并 `TradeEngineService`、`SimTradeService`、`BacktestRunner`，零冲突，双方逻辑共存 |
| 2 | 启动失败：`No qualifying bean of type TgSignalSourceMapper` | `@MapperScan("com.yaob.mapper")` 不含 `com.yaob.telegram.mapper`；类上的 `@Mapper` 在存在 `@MapperScan` 时不会自动生效 | 改为 `@MapperScan({"com.yaob.mapper", "com.yaob.telegram.mapper"})` |
| 3 | 启动失败：`No qualifying bean of type SnapshotParserService` | 该类是纯函数工具，未标 `@Service`，轮询层却按构造器注入 | 补 `@Service`，逻辑保持无状态，单测仍可 `new` |

> **教训**：以上 2、3 都属于「单测全绿但 Spring 上下文起不来」的集成缺口。M1 的 84 个用例全部是 Mock 单测，没有一次真实启动。建议 P1 增加一个 `@SpringBootTest` 冒烟用例（H2 或 Testcontainers），否则每次发布仍要靠部署暴露这类问题。

### 10.4 回滚点

| 备份 | 路径 |
|---|---|
| 旧交付包 | `/opt/yaob-deploy.bak-20261203` |
| 旧 `.env` | `/opt/env.bak-20261203` |
| 代码回退 | `cd /opt/yaob-trading-system-v3 && git reset --hard 57c4a97` 后重建镜像 |

数据库表结构不需要回退：`tg_*` 与 `source` 列对旧代码无副作用，且已有快照/审计数据价值。

---

### 10.5 v3.15 MTProto 改造实录（2026-12-03 下午）

**起因**：信号群 `t.me/c/2568478710/926111` 是私有超级群/频道，群不归用户所有，拿不到管理员权限，
Bot 无法被拉进群，Bot API 方案不可用。改用用户账号以普通成员身份被动读取。

**已完成**

| 项 | 内容 |
|---|---|
| 新增容器 | `yaob-tg-ingest:1.0.0`（226MB，Python 3.11 + Telethon 1.46，非 root，只读监听） |
| 新增接口 | `POST /api/internal/tg/ingest`，令牌常量时间校验，`tg.enabled=false` 时 503 |
| 模式开关 | `TG_MODE=mtproto`，后端不再发起 `getUpdates` 长轮询 |
| 下游复用 | 解析 / 白名单 / 幂等落库 / 差异 / R1–R11 闸口 / 执行，未改一行 |
| 安全 | nginx 对外 404 屏蔽 `/yaob/api/internal/`；采集器在容器网络内直连 `backend:8100` |
| 镜像版本 | backend 升至 `3.15.0` |
| 自检 | `verify-tg.sh` 16 通过 / 0 失败 |

**实测发现的两个环境硬约束**

1. **Telegram 直连不通**：`149.154.167.51`、`149.154.175.50`、`149.154.167.91`、`91.108.56.130`
   的 443 端口全部超时，`api.telegram.org` 的 DNS 被污染成 Facebook 网段。
   → 采集器必须经宿主机代理 `10809`（sing-box，监听 `0.0.0.0`，CONNECT 实测返回 `200`）。
2. **Maven 直连 Central 挂起**：`docker compose build` 卡 30 分钟无进展，构建容器 `.m2` 停在 137M。
   → 后端 `Dockerfile` 增加 `MAVEN_PROXY_HOST` / `MAVEN_PROXY_PORT` 构建参数，
   compose `build.args` 从 `.env` 取值；补齐依赖后整体构建 18 分钟完成。

**另外发现但本次未改的存量问题**

`.env` 里 `ADMIN_PASSWORD_HASH=$2b$10$...` 会被 compose 当作变量插值（每次 compose 命令都告警
`The "dD4OT" variable is not set`）。当前不影响运行——管理员口令在首次部署时已写入数据库，
`AdminBootstrap` 只在哈希仍是占位符时才注入。但**将来若需重新注入会失败**。
修法是把 `.env` 中的 `$` 写成 `$$`，并在 `deploy.sh` 写 SQL 时还原。属独立修复项，本次未动。

**提交链**

| 提交 | 内容 |
|---|---|
| `4a9533b` | MTProto 采集器 + 内部接收接口 + 模式开关 + nginx 屏蔽 |
| `5faadbf` | Dockerfile 支持构建期 Maven 代理 |
| `ec3e0f9` | 固定 telethon/aiohttp 版本，pip 默认清华源 |
| `002fcaa` | COPY 目标改 `./`，兼容经典 builder |

**当前状态**：`TG_ENABLED=false`，采集器未启动（缺 `TG_API_ID` / `TG_API_HASH` / `TG_SESSION`）。
后端 `TG_MODE=mtproto` 已生效，但不接收任何消息，也不会产生交易动作。

---

## 11. 已知限制

1. **解析是固定格式正则**，只认「当前全部持仓 / 持仓数量：N」的样本结构；对方改文案（换行、全角符号、加 emoji）会落到 `PARSE_INCOMPLETE` 并只留痕不执行，需更新正则或补样本。
2. **快照语义**：系统按「全量持仓快照差异」推断开平仓，不解析自然语言指令；同一账号两次快照间隔过长（>300s）按 `STALE` 处理。
3. **单实例假设**：长轮询游标存库，但设计为单后端实例；多实例部署会重复拉取（幂等键可兜住下单，仍建议单实例或加分布式锁）。
4. **不挂交易所止损单**：跟单仓的保护依赖后端进程轮询，进程挂掉期间无保护（与主策略一致，属既有设计）。
5. **回执只走私聊**：执行结果通过 Bot 私聊推送给跟随用户，不回群，避免在信号群暴露跟随者仓位。
