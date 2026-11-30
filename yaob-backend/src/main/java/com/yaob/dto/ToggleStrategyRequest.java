package com.yaob.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
public class ToggleStrategyRequest {
    @NotBlank(message = "策略key不能为空")
    private String strategy;
}
