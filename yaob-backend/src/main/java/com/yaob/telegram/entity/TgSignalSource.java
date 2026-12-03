package com.yaob.telegram.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Telegram 系统级信号源。
 *
 * <p>字段与 db/migration_v3.14_tg_follow.sql 的 tg_signal_source 一一对应；
 * bot_token_enc 只存密文，禁止明文落库或进日志。
 */
@Data
@TableName("tg_signal_source")
public class TgSignalSource {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;
    @TableField("bot_token_enc")
    private String botTokenEnc;
    @TableField("chat_id")
    private String chatId;
    @TableField("chat_title")
    private String chatTitle;
    @TableField("sender_whitelist")
    private String senderWhitelist;
    @TableField("account_name")
    private String accountName;
    @TableField("enabled")
    private Boolean enabled;
    @TableField("status")
    private String status;
    @TableField("last_update_id")
    private Long lastUpdateId;
    @TableField("paused")
    private Boolean paused;
    @TableField("created_at")
    private LocalDateTime createdAt;
    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
