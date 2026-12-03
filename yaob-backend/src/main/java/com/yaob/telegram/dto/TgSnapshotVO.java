package com.yaob.telegram.dto;

import lombok.Data;

import java.time.LocalDateTime;

/** 快照日志视图。 */
@Data
public class TgSnapshotVO {
    private Long id;
    private String accountName;
    private String parseStatus;
    private Integer expectedCount;
    private LocalDateTime messageTime;
    private String rawText;
    private LocalDateTime receivedAt;
}
