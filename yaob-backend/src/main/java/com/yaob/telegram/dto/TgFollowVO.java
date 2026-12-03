package com.yaob.telegram.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 用户跟随配置视图。 */
@Data
public class TgFollowVO {
    private Long id;
    private Long sourceId;
    private String accountName;
    private Boolean enabled;
    private BigDecimal followPct;
    private Integer leverage;
    private Integer maxPositions;
    private Boolean allowOpen;
    private Boolean allowClose;
    private Boolean allowReverse;
    private Integer cooldownSec;
    private String executionMode;
    private LocalDateTime lastSyncAt;
}
