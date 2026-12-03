package com.yaob.telegram.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

/**
 * getUpdates 返回的最小消息结构。只取 Bot API 的 message 更新，
 * 其余字段（照片、键盘等）一律忽略。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TgUpdate {

    @JsonProperty("update_id")
    private long updateId;

    private TgMessage message;

    public boolean hasText() {
        return message != null && message.getText() != null && !message.getText().trim().isEmpty();
    }

    /** 白名单匹配用：username 优先，回退 first_name */
    public String senderName() {
        if (message == null || message.getFrom() == null) {
            return null;
        }
        TgUser from = message.getFrom();
        if (from.getUsername() != null && !from.getUsername().trim().isEmpty()) {
            return from.getUsername();
        }
        return from.getFirstName();
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TgMessage {
        @JsonProperty("message_id")
        private long messageId;
        private long date;
        private String text;
        private TgUser from;
        private TgChat chat;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TgUser {
        private long id;
        private String username;
        @JsonProperty("first_name")
        private String firstName;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TgChat {
        private long id;
        private String title;
        private String username;
    }
}
