package com.yaob.telegram.client;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

/** 游标、退避、白名单的纯逻辑单测；本地无 Maven 时可用 TgClientSelfCheck。 */
class TgClientLogicTest {

    @Test
    @DisplayName("首次启动跳过历史，之后从 +1 继续")
    void cursorShouldSkipHistory() {
        TgPollingCursor cursor = new TgPollingCursor(0L);
        assertEquals(0L, cursor.startupOffset());
        cursor.skipHistory(12345L);
        assertEquals(12346L, cursor.nextOffset());
        assertEquals(12346L, cursor.advance(100L), "乱序 update 不得倒退游标");
        assertEquals(12347L, cursor.advance(12346L));
    }

    @Test
    @DisplayName("已有游标时直接从 +1 恢复")
    void cursorShouldResume() {
        assertEquals(1000L, new TgPollingCursor(999L).startupOffset());
    }

    @Test
    @DisplayName("异常退避 1s→2s→4s→…→30s 封顶")
    void backoffShouldCapAt30s() {
        assertEquals(0L, TgPollingCursor.retryDelayMs(0, 1000L, 30000L));
        assertEquals(1000L, TgPollingCursor.retryDelayMs(1, 1000L, 30000L));
        assertEquals(2000L, TgPollingCursor.retryDelayMs(2, 1000L, 30000L));
        assertEquals(4000L, TgPollingCursor.retryDelayMs(3, 1000L, 30000L));
        assertEquals(30000L, TgPollingCursor.retryDelayMs(20, 1000L, 30000L));
    }

    @Test
    @DisplayName("Token 只保留后 4 位")
    void tokenShouldBeMasked() {
        assertEquals("****abcd", TgPollingCursor.maskToken("1234567890abcd"));
        assertEquals("****", TgPollingCursor.maskToken("abc"));
    }

    @Test
    @DisplayName("白名单为空拒绝所有；username/id 大小写不敏感")
    void whitelistShouldRejectByDefault() {
        assertFalse(TgWhitelist.isAllowed("alice", 123L, null));
        assertFalse(TgWhitelist.isAllowed("alice", 123L, Collections.<String>emptySet()));
        assertTrue(TgWhitelist.isAllowed("Alice", 123L, Arrays.asList("alice")));
        assertTrue(TgWhitelist.isAllowed("nobody", 123L, Arrays.asList("@bob", "123")));
        assertFalse(TgWhitelist.isAllowed("eve", 999L, Arrays.asList("alice", "123")));
    }
}
