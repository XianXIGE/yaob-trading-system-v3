package com.yaob.telegram.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 用户跟随配置。
 *
 * <p>字段与 db/migration_v3.14_tg_follow.sql 的 tg_follow_config 一一对应。
 */
@Data
@TableName("tg_follow_config")
public class TgFollowConfig {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;
    @TableField("user_id")
    private Long userId;
    @TableField("source_id")
    private Long sourceId;
    @TableField("account_name")
    private String accountName;
    @TableField("enabled")
    private Boolean enabled;
    @TableField("follow_pct")
    private BigDecimal followPct;
    @TableField("leverage")
    private Integer leverage;
    @TableField("max_positions")
    private Integer maxPositions;
    @TableField("allow_open")
    private Boolean allowOpen;
    @TableField("allow_close")
    private Boolean allowClose;
    @TableField("allow_reverse")
    private Boolean allowReverse;
    @TableField("cooldown_sec")
    private Integer cooldownSec;
    @TableField("max_age_sec")
    private Integer maxAgeSec;
    @TableField("execution_mode")
    private String executionMode;
    @TableField("last_sync_at")
    private LocalDateTime lastSyncAt;
    @TableField("created_at")
    private LocalDateTime createdAt;
    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
