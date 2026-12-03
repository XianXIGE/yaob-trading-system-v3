package com.yaob.telegram.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 健康检查视图。 */
@Data
public class TgHealthVO {
    private Boolean enabled;
    private Boolean pollerRunning;
    private LocalDateTime lastSnapshotAt;
    private String lastError;
}
