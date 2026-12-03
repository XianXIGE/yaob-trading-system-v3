package com.yaob.telegram.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

import java.math.BigDecimal;

/** 用户订阅/更新跟随配置。LIVE 需 confirmLive=true 且 M0 验收签字。 */
@Data
public class TgFollowRequest {

    @NotNull(message = "信号源不能为空")
    private Long sourceId;

    @NotBlank(message = "账号名不能为空")
    private String accountName = "熬鹰";

    private Boolean enabled = false;

    @DecimalMin(value = "0", message = "跟随比例不能为负")
    @DecimalMax(value = "20", message = "跟随比例上限 20%")
    private BigDecimal followPct = new BigDecimal("5");

    @Min(value = 1, message = "杠杆至少 1x")
    @jakarta.validation.constraints.Max(value = 20, message = "杠杆上限 20x")
    private Integer leverage = 2;

    @Min(value = 1, message = "至少允许 1 个持仓")
    private Integer maxPositions = 3;

    private Boolean allowOpen = true;
    private Boolean allowClose = true;
    private Boolean allowReverse = true;

    @Min(value = 0, message = "冷却秒数不能为负")
    private Integer cooldownSec = 60;

    @Pattern(regexp = "DRY|LIVE", message = "执行模式只能是 DRY 或 LIVE")
    private String executionMode = "DRY";

    /** LIVE 二次确认标志；未确认时强制降级为 DRY */
    private Boolean confirmLive = false;
}
