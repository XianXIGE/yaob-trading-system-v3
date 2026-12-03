package com.yaob.telegram.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.util.List;

/** 管理员保存信号源；Token 提交后立即加密入库，返回体只含掩码。 */
@Data
public class TgSourceRequest {

    @NotBlank(message = "Bot Token 不能为空")
    private String token;

    @NotBlank(message = "chatId 不能为空")
    private String chatId;

    private String chatTitle;

    private List<String> senderWhitelist;

    @NotBlank(message = "账号名不能为空")
    private String accountName = "熬鹰";

    private Boolean enabled = false;
}
