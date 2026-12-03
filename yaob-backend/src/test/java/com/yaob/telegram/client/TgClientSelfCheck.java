package com.yaob.telegram.client;

import java.util.Arrays;
import java.util.Collections;

/**
 * 无 Maven 环境下的本地自检（纯 JDK 8+，无 JUnit 依赖）。
 * 运行方式见 SnapshotParserSelfCheck。
 */
public final class TgClientSelfCheck {

    private static int passed;

    public static void main(String[] args) {
        TgPollingCursor fresh = new TgPollingCursor(0L);
        check("首次启动 offset=0", fresh.startupOffset() == 0L, str(fresh.startupOffset()));
        fresh.skipHistory(12345L);
        check("跳过历史后 offset=12346", fresh.nextOffset() == 12346L, str(fresh.nextOffset()));
        check("重复 update 不倒退", fresh.advance(100L) == 12346L, str(fresh.advance(100L)));
        check("顺序推进", fresh.advance(12346L) == 12347L, str(fresh.nextOffset()));

        TgPollingCursor resumed = new TgPollingCursor(999L);
        check("恢复启动 offset=1000", resumed.startupOffset() == 1000L, str(resumed.startupOffset()));

        check("退避 1/2/4/8/16/30s",
                TgPollingCursor.retryDelayMs(1, 1000L, 30000L) == 1000L
                && TgPollingCursor.retryDelayMs(2, 1000L, 30000L) == 2000L
                && TgPollingCursor.retryDelayMs(3, 1000L, 30000L) == 4000L
                && TgPollingCursor.retryDelayMs(4, 1000L, 30000L) == 8000L
                && TgPollingCursor.retryDelayMs(5, 1000L, 30000L) == 16000L
                && TgPollingCursor.retryDelayMs(6, 1000L, 30000L) == 30000L
                && TgPollingCursor.retryDelayMs(20, 1000L, 30000L) == 30000L, "backoff");
        check("无失败不延迟", TgPollingCursor.retryDelayMs(0, 1000L, 30000L) == 0L, "backoff(0)");

        check("Token 掩码", "****abcd".equals(TgPollingCursor.maskToken("1234567890abcd")),
                TgPollingCursor.maskToken("1234567890abcd"));
        check("短 Token 掩码", "****".equals(TgPollingCursor.maskToken("abc")),
                TgPollingCursor.maskToken("abc"));

        check("空白名单拒绝", !TgWhitelist.isAllowed("alice", 123L, Collections.<String>emptySet()), "empty");
        check("null 白名单拒绝", !TgWhitelist.isAllowed("alice", 123L, null), "null");
        check("username 命中", TgWhitelist.isAllowed("alice", 123L, Arrays.asList("bob", "alice")), "username");
        check("数字 id 命中", TgWhitelist.isAllowed("nobody", 123L, Arrays.asList("@bob", "123")), "id");
        check("大小写不敏感", TgWhitelist.isAllowed("Alice", 123L, Arrays.asList("alice")), "case");
        check("不在白名单拒绝", !TgWhitelist.isAllowed("eve", 999L, Arrays.asList("alice", "123")), "reject");

        System.out.println("TgClientSelfCheck: " + passed + " checks passed");
        if (passed != 15) {
            throw new AssertionError("期望 15 项通过，实际 " + passed);
        }
    }

    private static void check(String name, boolean ok, String actual) {
        if (!ok) {
            throw new AssertionError("FAIL " + name + " -> " + actual);
        }
        passed++;
    }

    private static String str(Object o) {
        return String.valueOf(o);
    }
}
