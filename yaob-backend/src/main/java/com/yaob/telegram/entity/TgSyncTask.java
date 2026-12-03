package com.yaob.telegram.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 跟单差异动作与执行记录。
 *
 * <p>字段与 db/migration_v3.14_tg_follow.sql 的 tg_sync_task 一一对应；
 * 唯一键 uk_idem(snapshot_id, user_id, action, symbol) 保证执行幂等。
 */
@Data
@TableName("tg_sync_task")
public class TgSyncTask {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;
    @TableField("snapshot_id")
    private Long snapshotId;
    @TableField("user_id")
    private Long userId;
    @TableField("source_id")
    private Long sourceId;
    @TableField("account_name")
    private String accountName;
    @TableField("action")
    private String action;
    @TableField("symbol")
    private String symbol;
    @TableField("direction")
    private String direction;
    @TableField("plan_qty")
    private BigDecimal planQty;
    @TableField("leverage")
    private Integer leverage;
    @TableField("client_order_id")
    private String clientOrderId;
    @TableField("exchange_order_id")
    private String exchangeOrderId;
    @TableField("status")
    private String status;
    @TableField("reject_rule")
    private String rejectRule;
    @TableField("reject_reason")
    private String rejectReason;
    @TableField("created_at")
    private LocalDateTime createdAt;
    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
