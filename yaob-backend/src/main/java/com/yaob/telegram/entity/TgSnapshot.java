package com.yaob.telegram.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Telegram 持仓快照留痕。
 *
 * <p>字段与 db/migration_v3.14_tg_follow.sql 的 tg_snapshot 一一对应；
 * 唯一键 uk_source_message(source_id, message_id) 用于去重。
 */
@Data
@TableName("tg_snapshot")
public class TgSnapshot {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;
    @TableField("source_id")
    private Long sourceId;
    @TableField("message_id")
    private Long messageId;
    @TableField("sender")
    private String sender;
    @TableField("account_name")
    private String accountName;
    @TableField("raw_text")
    private String rawText;
    @TableField("parsed_json")
    private String parsedJson;
    @TableField("positions_json")
    private String positionsJson;
    @TableField("expected_count")
    private Integer expectedCount;
    @TableField("parse_status")
    private String parseStatus;
    @TableField("message_time")
    private LocalDateTime messageTime;
    @TableField("received_at")
    private LocalDateTime receivedAt;
}
