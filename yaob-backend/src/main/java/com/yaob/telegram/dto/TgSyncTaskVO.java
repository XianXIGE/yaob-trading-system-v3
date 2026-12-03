package com.yaob.telegram.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 同步任务日志视图。 */
@Data
public class TgSyncTaskVO {
    private Long id;
    private String action;
    private String symbol;
    private String direction;
    private BigDecimal planQty;
    private Integer leverage;
    private String clientOrderId;
    private String exchangeOrderId;
    private String status;
    private String rejectRule;
    private String rejectReason;
    private LocalDateTime createdAt;
}
