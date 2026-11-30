package com.yaob.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

import java.math.BigDecimal;

@Data
public class ControlRequest {
    /** 开仓保证金：允许为 null（部分更新），但不为 null 时必须 > 0 */
    @DecimalMin(value = "0", inclusive = false, message = "开仓保证金必须大于0")
    private BigDecimal openMargin;

    /** 杠杆：允许为 null（部分更新），但不为 null 时必须在 1-150 */
    @Min(value = 1, message = "杠杆最小为1")
    @Max(value = 150, message = "杠杆最大为150")
    private Integer leverage;
}
