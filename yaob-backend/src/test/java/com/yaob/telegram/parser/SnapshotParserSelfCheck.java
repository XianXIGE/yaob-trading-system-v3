package com.yaob.telegram.parser;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 无 Maven 环境下的本地自检入口（纯 JDK 8+，无 JUnit 依赖）。
 *
 * <p>运行：
 * <pre>
 *   javac -encoding UTF-8 -d /tmp/tgcheck \
 *     src/main/java/com/yaob/telegram/parser/*.java \
 *     src/test/java/com/yaob/telegram/parser/SnapshotParserSelfCheck.java
 *   java -cp /tmp/tgcheck com.yaob.telegram.parser.SnapshotParserSelfCheck
 * </pre>
 * 正式 CI 以 {@link SnapshotParserServiceTest} 为准。
 */
public final class SnapshotParserSelfCheck {

    private static final LocalDateTime SAMPLE_TIME =
            LocalDateTime.of(2026, 12, 3, 9, 55, 28);

    private static final String REAL_SAMPLE =
            "熬鹰当前全部持仓\n"
            + "持仓数量：1\n"
            + "1. 币种：ANTUSDT 永续 | 全仓 | 2x\n"
            + "方向：做空 🟥\n"
            + "持仓量：8095.24 ANT\n"
            + "开仓均价：109.63 USDT\n"
            + "当前价格：112.57 USDT\n"
            + "标记价格：112.57 USDT\n"
            + "保证金：455623.22 USDT (全仓)\n"
            + "实际杠杆：1.94x\n"
            + "强平价格：163.58 USDT\n"
            + "浮动收益：-23730.30 USDT (-5.21%)\n"
            + "已实现盈亏：0.00 USDT\n"
            + "总保证金：455623.22 USDT\n"
            + "总浮动收益：-23730.30 USDT\n"
            + "总已实现盈亏：0.00 USDT\n"
            + "更新时间：2026-12-03 09:55:28 UTC+8";

    private static int passed;

    public static void main(String[] args) {
        SnapshotParserService parser = new SnapshotParserService();

        ParsedSnapshot real = parser.parse(REAL_SAMPLE, SAMPLE_TIME, 300);
        check("真实样本状态=PARSED", real.getStatus() == ParseStatus.PARSED, str(real));
        check("账号=熬鹰", "熬鹰".equals(real.getAccount()), str(real.getAccount()));
        check("预期条数=1", Integer.valueOf(1).equals(real.getExpectedCount()), str(real.getExpectedCount()));
        List<ParsedPosition> ps = real.getPositions();
        check("持仓条数=1", ps.size() == 1, str(ps.size()));
        if (ps.size() == 1) {
            ParsedPosition p = ps.get(0);
            check("symbol=ANTUSDT", "ANTUSDT".equals(p.getSymbol()), str(p.getSymbol()));
            check("direction=SHORT", "SHORT".equals(p.getDirection()), str(p.getDirection()));
            check("qty=8095.24", new BigDecimal("8095.24").equals(p.getQty()), str(p.getQty()));
            check("entry=109.63", new BigDecimal("109.63").equals(p.getEntryPrice()), str(p.getEntryPrice()));
            check("current=112.57", new BigDecimal("112.57").equals(p.getCurrentPrice()), str(p.getCurrentPrice()));
            check("leverage=2(非实际杠杆1.94)", Integer.valueOf(2).equals(p.getLeverage()), str(p.getLeverage()));
            check("marginMode=cross", "cross".equals(p.getMarginMode()), str(p.getMarginMode()));
        }

        ParsedSnapshot ignored = parser.parse("今日行情\n持仓数量：1", SAMPLE_TIME, 300);
        check("非快照=IGNORED", ignored.getStatus() == ParseStatus.IGNORED, str(ignored.getStatus()));

        ParsedSnapshot mismatch = parser.parse(REAL_SAMPLE.replace("持仓数量：1", "持仓数量：2"), SAMPLE_TIME, 300);
        check("条数不符=PARSE_INCOMPLETE", mismatch.getStatus() == ParseStatus.PARSE_INCOMPLETE, str(mismatch.getStatus()));

        ParsedSnapshot missing = parser.parse(REAL_SAMPLE.replace("当前价格：112.57 USDT\n", ""), SAMPLE_TIME, 300);
        check("缺字段=PARSE_INCOMPLETE", missing.getStatus() == ParseStatus.PARSE_INCOMPLETE, str(missing.getStatus()));

        ParsedSnapshot stale = parser.parse(REAL_SAMPLE, SAMPLE_TIME.plusMinutes(6), 300);
        check("过期=STALE", stale.getStatus() == ParseStatus.STALE, str(stale.getStatus()));

        ParsedSnapshot empty = parser.parse("熬鹰当前全部持仓\n持仓数量：0\n更新时间：2026-12-03 09:55:28 UTC+8",
                SAMPLE_TIME, 300);
        check("0持仓=PARSED", empty.getStatus() == ParseStatus.PARSED, str(empty.getStatus()));

        System.out.println("SnapshotParserSelfCheck: " + passed + " checks passed");
        if (passed != 16) {
            throw new AssertionError("期望 16 项通过，实际 " + passed);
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
