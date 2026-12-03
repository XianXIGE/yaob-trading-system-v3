package com.yaob.telegram.dto;

import lombok.Data;

import java.util.List;

/** 信号源视图，Token 只返回掩码。 */
@Data
public class TgSourceVO {
    private Long id;
    private String chatId;
    private String chatTitle;
    private String accountName;
    private Boolean enabled;
    private String status;
    private Boolean paused;
    private String tokenMasked;
    private List<String> senderWhitelist;
}
