package com.yaob.telegram.client;

import java.util.Collection;
import java.util.Locale;

/**
 * 发送者白名单校验（纯函数）。
 *
 * <p>白名单为空视为拒绝所有消息——防止误配导致任意群成员可驱动交易。
 */
public final class TgWhitelist {

    private TgWhitelist() {
    }

    /**
     * @param username Telegram username（不带 @）
     * @param senderId Telegram user id
     * @param whitelist 配置白名单，元素可为 username 或数字 id 字符串
     */
    public static boolean isAllowed(String username, Long senderId, Collection<String> whitelist) {
        if (whitelist == null || whitelist.isEmpty()) {
            return false;
        }
        for (String raw : whitelist) {
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            String entry = raw.trim().replaceFirst("^@", "");
            if (senderId != null && entry.equals(String.valueOf(senderId))) {
                return true;
            }
            if (username != null && entry.toLowerCase(Locale.ROOT)
                    .equals(username.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}
