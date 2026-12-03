package com.yaob.telegram.config;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import java.math.BigDecimal;

/**
 * 跟单模块配置。前缀 tg，独立文件 application-tg.yml（A5 负责在主配置 import）。
 * 默认 tg.enabled=false，合并到 main 后对现有策略零影响。
 */
@Data
@Component
@Validated
@ConfigurationProperties(prefix = "tg")
public class TgProperties {

    /** 总开关；LIVE 需 M0 验收签字后才允许打开 */
    private boolean enabled = false;

    @NotBlank
    private String apiBase = "https://api.telegram.org";

    /** 可选 HTTP 代理，格式 host:port；为空则直连 */
    private String proxy = "";

    @Min(1) @Max(60)
    private int pollTimeoutSec = 10;

    @Min(0)
    private int pollIdleMs = 500;

    /** 快照最大时效（秒） */
    @Min(1)
    private int maxAgeSec = 300;

    @Min(0)
    private int cooldownSec = 60;

    @DecimalMin("0") @DecimalMax("20")
    private BigDecimal followPctDefault = new BigDecimal("5");

    @DecimalMin("1") @DecimalMax("20")
    private BigDecimal followPctMax = new BigDecimal("20");

    @Min(1) @Max(15)
    private int maxPositions = 3;

    private String scanKeyword = "当前全部持仓";
}
