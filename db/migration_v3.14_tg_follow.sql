-- =====================================================
-- migration_v3.14_tg_follow.sql
-- Telegram 持仓快照跟单模块 DDL（M1 / D8 独占）
-- 目标库：MySQL 8.0 + InnoDB + utf8mb4
-- 执行顺序：schema.sql -> migration_v3.13_realtime.sql -> 本文件
-- -----------------------------------------------------
-- 并行期约束（见 M0-M1并行开发计划.md）：
--   1. 本文件是 M1 唯一 DDL 落点；开发期禁止修改 db/schema.sql。
--   2. 集成日由 M0/B1 把本文件内容合并进 schema.sql，二者必须保持一致。
--   3. 不使用 AFTER reduce_price —— 该列在旧库缺失，是 v3.13 已知失败点（C4）。
--   4. 全脚本幂等，可重复执行；新增列/索引先查 information_schema。
-- =====================================================

USE yaob_v3;

-- -------------------------------------------------------
-- 1. 系统级信号源（管理员配置，全局唯一启用）
-- -------------------------------------------------------
CREATE TABLE IF NOT EXISTS `tg_signal_source` (
  `id`              BIGINT       NOT NULL AUTO_INCREMENT,
  `bot_token_enc`   TEXT         NOT NULL COMMENT 'CryptoUtil AES-GCM: Base64(iv):Base64(ct)，严禁明文',
  `chat_id`         VARCHAR(64)  NOT NULL,
  `chat_title`      VARCHAR(128) NULL,
  `sender_whitelist` JSON        NOT NULL COMMENT '白名单发送者用户名/ID数组',
  `account_name`    VARCHAR(64)  NOT NULL DEFAULT '熬鹰' COMMENT '消息头账号名，多主账号分流',
  `enabled`         TINYINT(1)   NOT NULL DEFAULT 0,
  `status`          VARCHAR(16)  NOT NULL DEFAULT 'DISCONNECTED' COMMENT 'DISCONNECTED/CONNECTED/ERROR',
  `last_update_id`  BIGINT       NOT NULL DEFAULT 0 COMMENT 'getUpdates 游标；首次启动跳过历史',
  `paused`          TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '管理员全局急停，不自动平仓',
  `created_at`      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at`      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_chat` (`chat_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Telegram 信号源';

-- -------------------------------------------------------
-- 2. 用户跟随配置
-- -------------------------------------------------------
CREATE TABLE IF NOT EXISTS `tg_follow_config` (
  `id`             BIGINT       NOT NULL AUTO_INCREMENT,
  `user_id`        BIGINT       NOT NULL,
  `source_id`      BIGINT       NOT NULL,
  `account_name`   VARCHAR(64)  NOT NULL DEFAULT '熬鹰',
  `enabled`        TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '默认关闭；实盘需 VIP + 二次确认',
  `follow_pct`     DECIMAL(5,2) NOT NULL DEFAULT 5.00 COMMENT '跟随比例，默认5%，上限20%',
  `leverage`       INT          NOT NULL DEFAULT 2,
  `max_positions`  INT          NOT NULL DEFAULT 3 COMMENT '跟单持仓数上限，硬上限15',
  `allow_open`     TINYINT(1)   NOT NULL DEFAULT 1,
  `allow_close`    TINYINT(1)   NOT NULL DEFAULT 1,
  `allow_reverse`  TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '0=反转仅告警',
  `cooldown_sec`   INT          NOT NULL DEFAULT 60,
  `max_age_sec`    INT          NOT NULL DEFAULT 300,
  `execution_mode` VARCHAR(8)   NOT NULL DEFAULT 'DRY' COMMENT 'DRY/LIVE；LIVE 需 M0 验收签字',
  `last_sync_at`   DATETIME     NULL,
  `created_at`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_user_source_account` (`user_id`, `source_id`, `account_name`),
  CONSTRAINT `fk_tfc_user` FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON DELETE CASCADE,
  CONSTRAINT `fk_tfc_source` FOREIGN KEY (`source_id`) REFERENCES `tg_signal_source`(`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户跟随配置';

-- -------------------------------------------------------
-- 3. 快照留痕（原文永久保留，用于审计与复盘）
-- -------------------------------------------------------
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

-- -------------------------------------------------------
-- 4. 差异动作与执行记录
-- -------------------------------------------------------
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
  `status`           VARCHAR(16)   NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/SUCCESS/FAILED/REJECTED/ALERT',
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

-- -------------------------------------------------------
-- 5. 既有表变更（幂等；不用 ADD COLUMN IF NOT EXISTS，MySQL 8 不支持）
--    strategy 保持 CHAR(1)：跟单仓写 'T'，source 才是区分维度。
-- -------------------------------------------------------
DROP PROCEDURE IF EXISTS `tg_migration_add_source`;
DELIMITER $$
CREATE PROCEDURE `tg_migration_add_source`()
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'open_positions'
      AND COLUMN_NAME = 'source'
  ) THEN
    ALTER TABLE `open_positions`
      ADD COLUMN `source` VARCHAR(16) NOT NULL DEFAULT 'STRATEGY'
      COMMENT 'STRATEGY/MANUAL/TELEGRAM_FOLLOW';
  END IF;

  IF NOT EXISTS (
    SELECT 1 FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE()
      AND TABLE_NAME = 'open_positions'
      AND INDEX_NAME = 'idx_user_source_status'
  ) THEN
    ALTER TABLE `open_positions`
      ADD KEY `idx_user_source_status` (`user_id`, `source`, `status`);
  END IF;
END$$
DELIMITER ;

CALL `tg_migration_add_source`();
DROP PROCEDURE IF EXISTS `tg_migration_add_source`;
