package com.yaob.telegram.client;

/**
 * getUpdates 游标与退避计算（纯函数，无 IO）。
 *
 * <p>需求：Bot API 只读最新消息。首次启动先把库里 last_update_id=0 的源推进到
 * 当前最大 update_id，随后从 +1 开始，避免回放历史消息造成重复开平仓。
 */
public final class TgPollingCursor {

    private long lastUpdateId;

    public TgPollingCursor(long persistedLastUpdateId) {
        this.lastUpdateId = Math.max(0L, persistedLastUpdateId);
    }

    /** 后续 poll 使用的 offset：仅严格大于已处理消息的 update_id 才会被返回。 */
    public long nextOffset() {
        return lastUpdateId + 1L;
    }

    /** 首次启动：已持久化游标为 0 时从 0 拉一条取最大值；否则直接从 +1 继续。 */
    public long startupOffset() {
        return lastUpdateId == 0L ? 0L : nextOffset();
    }

    /** 用启动时抓到的最大 update_id 跳过历史；之后所有历史消息都不会再返回。 */
    public void skipHistory(long maxUpdateId) {
        if (maxUpdateId > lastUpdateId) {
            lastUpdateId = maxUpdateId;
        }
    }

    /** 顺序推进游标；乱序或重复的 update_id 不会倒退。 */
    public long advance(long updateId) {
        if (updateId > lastUpdateId) {
            lastUpdateId = updateId;
        }
        return nextOffset();
    }

    public long getLastUpdateId() {
        return lastUpdateId;
    }

    /**
     * 异常退避：base 起步，翻倍至 max。
     * failures 从 1 开始；0 或负数返回 0。
     */
    public static long retryDelayMs(int failures, long baseMs, long maxMs) {
        if (failures <= 0) {
            return 0L;
        }
        long delay = Math.max(1L, baseMs);
        long cap = Math.max(delay, maxMs);
        for (int i = 1; i < failures; i++) {
            if (delay >= cap / 2L) {
                return cap;
            }
            delay *= 2L;
        }
        return Math.min(delay, cap);
    }

    /** Token 掩码：日志/API 响应只保留后 4 位。 */
    public static String maskToken(String token) {
        if (token == null || token.isEmpty()) {
            return "";
        }
        if (token.length() <= 8) {
            return "****";
        }
        return "****" + token.substring(token.length() - 4);
    }
}
