package com.yaob.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 回测触发入参（P0-1 回测/实盘双通道）。
 */
@Data
public class BacktestRequest {
    /** 策略 key（A-H），必填 */
    @NotBlank(message = "策略key不能为空")
    private String strategy;
    /** 标的交易对（币安全原始格式如 BTCUSDT），必填 */
    @NotBlank(message = "交易对symbol不能为空")
    private String symbol;
    /** K线周期（需 market_data 已落库），默认 1h */
    @NotBlank(message = "K线周期不能为空")
    private String interval = "1h";
    /** 回测起始时间戳(epoch ms) */
    @Min(value = 1, message = "回测起始时间非法")
    private long startTs;
    /** 回测结束时间戳(epoch ms) */
    @Min(value = 1, message = "回测结束时间非法")
    private long endTs;
    /** 假设往返滑点(%)，默认 0.05 */
    @DecimalMin(value = "0", message = "滑点不能为负")
    @DecimalMax(value = "100", message = "滑点不能超过100%")
    private double slippagePct = 0.05;
}
