-- -------------------------------------------------------
-- v3.13 系统优化改造 - 数据落库与回测/实盘双通道前置
-- 对应「妖币系统优化方案」P0-1 / P0-4
-- 执行方式: mysql -h127.0.0.1 -P3307 -uyaob -p yaob_v3 < migration_v3.13_realtime.sql
-- -------------------------------------------------------

-- 必须置于文件首行：initdb 的 mysql CLI 默认连接字符集可能是 latin1，
-- 会把本文件的中文按 latin1 解释并二次编码（出现「åšç©º」类乱码）。
SET NAMES utf8mb4;

-- 1) 行情K线落库表（回测数据源 + 波动率/ATR 计算原始数据）
CREATE TABLE IF NOT EXISTS `market_data` (
  `id`        BIGINT       NOT NULL AUTO_INCREMENT,
  `symbol`    VARCHAR(32)  NOT NULL COMMENT '币安全原始交易对(BTCUSDT)',
  `interval`  VARCHAR(8)   NOT NULL COMMENT 'K线周期: 1m/5m/15m/1h/4h/1d',
  `open_time` BIGINT       NOT NULL COMMENT 'K线开盘时间(币安毫秒时间戳)',
  `open`      DECIMAL(20,8) NOT NULL,
  `high`      DECIMAL(20,8) NOT NULL,
  `low`       DECIMAL(20,8) NOT NULL,
  `close`     DECIMAL(20,8) NOT NULL,
  `volume`    DECIMAL(24,8) NOT NULL DEFAULT 0,
  `quote_volume` DECIMAL(28,8) NOT NULL DEFAULT 0 COMMENT '成交额(USDT)',
  `created_at` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_sym_int_ot` (`symbol`, `interval`, `open_time`),
  KEY `idx_symbol_interval` (`symbol`, `interval`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='K线行情落库(回测数据源)';

-- 2) 回测结果归档表（回测/实盘双通道: 回测结论持久化）
CREATE TABLE IF NOT EXISTS `backtest_results` (
  `id`           BIGINT NOT NULL AUTO_INCREMENT,
  `user_id`      BIGINT NULL COMMENT '归属用户ID（数据隔离：查询必须按此字段过滤）',
  `strategy`     VARCHAR(8) NOT NULL COMMENT '策略A-H',
  `params_json`  TEXT NULL COMMENT '策略参数快照',
  `symbol`       VARCHAR(32) NOT NULL COMMENT '标的交易对',
  `interval`     VARCHAR(8) NOT NULL,
  `start_ts`     BIGINT NOT NULL COMMENT '回测起始时间戳',
  `end_ts`       BIGINT NOT NULL COMMENT '回测结束时间戳',
  `total_signals` INT NOT NULL DEFAULT 0,
  `total_trades`  INT NOT NULL DEFAULT 0,
  `win_trades`    INT NOT NULL DEFAULT 0,
  `lose_trades`   INT NOT NULL DEFAULT 0,
  `win_rate`      DECIMAL(6,4) NOT NULL DEFAULT 0 COMMENT '胜率(0-1)',
  `total_pnl`     DECIMAL(16,8) NOT NULL DEFAULT 0 COMMENT '累计盈亏(U)',
  `max_drawdown`  DECIMAL(10,4) NOT NULL DEFAULT 0 COMMENT '最大回撤(%)',
  `avg_win`       DECIMAL(16,8) NOT NULL DEFAULT 0,
  `avg_lose`      DECIMAL(16,8) NOT NULL DEFAULT 0,
  `sharpe`        DECIMAL(10,4) NOT NULL DEFAULT 0,
  `slippage_pct`  DECIMAL(6,4) NOT NULL DEFAULT 0 COMMENT '假设滑点(%)',
  `status`        VARCHAR(16) NOT NULL DEFAULT 'COMPLETED' COMMENT 'RUNNING/COMPLETED/FAILED',
  `created_at`    DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_bt_strategy` (`strategy`),
  KEY `idx_bt_user` (`user_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='回测结果归档表';

-- 2.1) 兼容已有 backtest_results 表：幂等补 user_id 列与索引（旧库升级路径）
SET @has_bt_user = (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='backtest_results' AND column_name='user_id');
SET @sql_bt_user = IF(@has_bt_user=0, 'ALTER TABLE `backtest_results` ADD COLUMN `user_id` BIGINT NULL COMMENT ''归属用户ID（数据隔离：查询必须按此字段过滤）''', 'SELECT ''backtest_results.user_id exists''');
PREPARE st_bt FROM @sql_bt_user; EXECUTE st_bt; DEALLOCATE PREPARE st_bt;

-- 索引同样幂等：已存在则跳过；历史 user_id 为 NULL 的行对任何用户都不可见，符合隔离预期
SET @has_bt_user_idx = (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='backtest_results' AND index_name='idx_bt_user');
SET @sql_bt_user_idx = IF(@has_bt_user_idx=0, 'CREATE INDEX `idx_bt_user` ON `backtest_results` (`user_id`, `id`)', 'SELECT ''idx_bt_user exists''');
PREPARE st_bt_idx FROM @sql_bt_user_idx; EXECUTE st_bt_idx; DEALLOCATE PREPARE st_bt_idx;

-- 3) open_positions 补齐风控参考位与 ATR 自适应止损字段 (v3.6 / v3.13 P0-3)
-- MySQL 8.0 不支持 ADD COLUMN IF NOT EXISTS (MariaDB 语法)，故用 information_schema 判断 + 动态 SQL。
-- 幂等：列已存在则跳过。
-- 重要：不再使用 AFTER `reduce_price` / AFTER `atr` 位置依赖——旧库可能不存在这些前置列，
--       会导致 ALTER 失败。新列统一追加到表末尾，字段顺序对 MyBatis-Plus 按名映射无影响。
SET @db = DATABASE();

-- 3.1 v3.6 G策略参考位（先补 5 列）
SET @has_risk_state = (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=@db AND table_name='open_positions' AND column_name='risk_state');
SET @sql_risk_state = IF(@has_risk_state=0, 'ALTER TABLE `open_positions` ADD COLUMN `risk_state` VARCHAR(16) NULL DEFAULT ''NONE'' COMMENT ''持仓风控状态: NONE/DEFENSE/RISK''', 'SELECT ''risk_state exists''');
PREPARE st FROM @sql_risk_state; EXECUTE st; DEALLOCATE PREPARE st;

SET @has_defense_price = (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=@db AND table_name='open_positions' AND column_name='defense_price');
SET @sql_defense_price = IF(@has_defense_price=0, 'ALTER TABLE `open_positions` ADD COLUMN `defense_price` DECIMAL(20,8) NULL COMMENT ''参考防守位(止损)''', 'SELECT ''defense_price exists''');
PREPARE st FROM @sql_defense_price; EXECUTE st; DEALLOCATE PREPARE st;

SET @has_target_price = (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=@db AND table_name='open_positions' AND column_name='target_price');
SET @sql_target_price = IF(@has_target_price=0, 'ALTER TABLE `open_positions` ADD COLUMN `target_price` DECIMAL(20,8) NULL COMMENT ''参考目标位(止盈)''', 'SELECT ''target_price exists''');
PREPARE st FROM @sql_target_price; EXECUTE st; DEALLOCATE PREPARE st;

SET @has_protect_price = (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=@db AND table_name='open_positions' AND column_name='protect_price');
SET @sql_protect_price = IF(@has_protect_price=0, 'ALTER TABLE `open_positions` ADD COLUMN `protect_price` DECIMAL(20,8) NULL COMMENT ''保护位(移动止损)''', 'SELECT ''protect_price exists''');
PREPARE st FROM @sql_protect_price; EXECUTE st; DEALLOCATE PREPARE st;

SET @has_reduce_price = (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=@db AND table_name='open_positions' AND column_name='reduce_price');
SET @sql_reduce_price = IF(@has_reduce_price=0, 'ALTER TABLE `open_positions` ADD COLUMN `reduce_price` DECIMAL(20,8) NULL COMMENT ''回踩减仓位''', 'SELECT ''reduce_price exists''');
PREPARE st FROM @sql_reduce_price; EXECUTE st; DEALLOCATE PREPARE st;

-- 3.2 v3.13 P0-3 ATR 自适应止损（2 列）
SET @has_atr = (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=@db AND table_name='open_positions' AND column_name='atr');
SET @sql_atr = IF(@has_atr=0, 'ALTER TABLE `open_positions` ADD COLUMN `atr` DECIMAL(12,8) NULL COMMENT ''开仓时ATR(14)，用于后续自适应风控''', 'SELECT ''atr exists''');
PREPARE st FROM @sql_atr; EXECUTE st; DEALLOCATE PREPARE st;

SET @has_atr_stop_price = (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=@db AND table_name='open_positions' AND column_name='atr_stop_price');
SET @sql_atr_stop_price = IF(@has_atr_stop_price=0, 'ALTER TABLE `open_positions` ADD COLUMN `atr_stop_price` DECIMAL(20,8) NULL COMMENT ''2xATR缓冲后的绝对止损价（更宽，防插针扫损）''', 'SELECT ''atr_stop_price exists''');
PREPARE st FROM @sql_atr_stop_price; EXECUTE st; DEALLOCATE PREPARE st;

-- 4) users 补齐熔断手动开关字段（v3.13 实体新增，早期 schema 未含此列）
--    缺列时后端登录后的所有用户查询都会报 Unknown column 'circuit_breaker_override'
--    幂等：列已存在则跳过。
SET @has_cb_override = (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='users' AND column_name='circuit_breaker_override');
SET @sql_cb_override = IF(@has_cb_override=0, 'ALTER TABLE `users` ADD COLUMN `circuit_breaker_override` TINYINT(1) NOT NULL DEFAULT 0 COMMENT ''手动强制关闭熔断(1=解除熔断恢复交易)''', 'SELECT ''users.circuit_breaker_override exists''');
PREPARE st_cb FROM @sql_cb_override; EXECUTE st_cb; DEALLOCATE PREPARE st_cb;

-- 5) 修正 F 策略容差参数（幂等）
--    tolerance_ratio 语义为「整个区间的百分之几」，代码按 /100 使用。
--    原默认 0.1 只剩区间 0.1% 容差（区间 10% 时仅 ±0.01%），F 长期不产生信号，改为 5。
--    仅当现存值 < 1 时更新，避免覆盖用户已手工调整的值。
UPDATE `strategy_configs`
   SET `params_json` = JSON_SET(`params_json`, '$.tolerance_ratio', 5)
 WHERE `strategy` = 'F'
   AND JSON_EXTRACT(`params_json`, '$.tolerance_ratio') IS NOT NULL
   AND CAST(JSON_UNQUOTE(JSON_EXTRACT(`params_json`, '$.tolerance_ratio')) AS DECIMAL(10,4)) < 1;

-- -------------------------------------------------------
-- 6) 修正 A/C/E 三策略的历史越界参数（幂等；仅当值仍为旧脏值时生效，
--    已人工调整过的值不会被覆盖）
--    A 止盈 800% → 300%：tp_ratio 口径为保证金收益率(含杠杆)，
--      5x 做空理论上限 500%，800% 需价格反向 160%，永不达成。
--    C 回撤 96% → 8%：原值要求自高点腰斩以上才做多，近乎永不触发。
--    E 止损 -86% → -20%、止盈 1200% → 600%：原止损越界，
--      运行时曾被静默替换为 -2.5% 执行，导致界面值与执行值不一致。
-- -------------------------------------------------------
UPDATE `strategy_configs`
   SET `tp_ratio` = 300,
       `params_json` = JSON_SET(`params_json`, '$.tp_ratio', 300)
 WHERE `strategy` = 'A' AND `tp_ratio` = 800;

UPDATE `strategy_configs`
   SET `params_json` = JSON_SET(`params_json`, '$.drop_threshold', 8)
 WHERE `strategy` = 'C'
   AND CAST(JSON_UNQUOTE(JSON_EXTRACT(`params_json`, '$.drop_threshold')) AS DECIMAL(10,2)) = 96;

UPDATE `strategy_configs`
   SET `sl_ratio` = -20,
       `params_json` = JSON_SET(`params_json`, '$.sl_ratio', -20)
 WHERE `strategy` = 'E' AND `sl_ratio` = -86;

UPDATE `strategy_configs`
   SET `tp_ratio` = 600,
       `params_json` = JSON_SET(`params_json`, '$.tp_ratio', 600)
 WHERE `strategy` = 'E' AND `tp_ratio` = 1200;
