package com.yaob.telegram.parser;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 快照解析器单测。样本来自需求文档第 7 章真实消息。
 */
class SnapshotParserServiceTest {

    private final SnapshotParserService parser = new SnapshotParserService();

    /** 真实样本；更新时间 2026-12-03 09:55:28 UTC+8 */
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

    private static final LocalDateTime SAMPLE_TIME =
            LocalDateTime.of(2026, 12, 3, 9, 55, 28);

    @Test
    @DisplayName("真实样本：全部字段解析正确，状态 PARSED")
    void realSampleShouldBeParsed() {
        ParsedSnapshot result = parser.parse(REAL_SAMPLE, SAMPLE_TIME, 300);

        assertEquals(ParseStatus.PARSED, result.getStatus(), result.getReason());
        assertTrue(result.isExecutable());
        assertEquals("熬鹰", result.getAccount());
        assertEquals(Integer.valueOf(1), result.getExpectedCount());
        assertEquals(SAMPLE_TIME, result.getMessageTime());

        List<ParsedPosition> positions = result.getPositions();
        assertEquals(1, positions.size());
        ParsedPosition p = positions.get(0);
        assertEquals("ANTUSDT", p.getSymbol());
        assertEquals("SHORT", p.getDirection());
        assertEquals(new BigDecimal("8095.24"), p.getQty());
        assertEquals(new BigDecimal("109.63"), p.getEntryPrice());
        assertEquals(new BigDecimal("112.57"), p.getCurrentPrice());
        assertEquals(Integer.valueOf(2), p.getLeverage(), "币种行 2x 是配置杠杆，非实际杠杆 1.94x");
        assertEquals("cross", p.getMarginMode());
    }

    @Test
    @DisplayName("非快照消息：IGNORED，不计数不执行")
    void nonSnapshotShouldBeIgnored() {
        ParsedSnapshot result = parser.parse("今天行情不错\n持仓数量：1", SAMPLE_TIME, 300);
        assertEquals(ParseStatus.IGNORED, result.getStatus());
        assertTrue(result.getPositions().isEmpty());
        assertFalse(result.isExecutable());
    }

    @Test
    @DisplayName("解析条数与持仓数量不符：PARSE_INCOMPLETE")
    void countMismatchShouldBeIncomplete() {
        String raw = REAL_SAMPLE.replace("持仓数量：1", "持仓数量：2");
        ParsedSnapshot result = parser.parse(raw, SAMPLE_TIME, 300);
        assertEquals(ParseStatus.PARSE_INCOMPLETE, result.getStatus());
        assertTrue(result.getReason().contains("不符"));
        assertFalse(result.isExecutable());
    }

    @Test
    @DisplayName("缺少字段：PARSE_INCOMPLETE")
    void missingFieldShouldBeIncomplete() {
        String raw = REAL_SAMPLE.replace("当前价格：112.57 USDT\n", "");
        ParsedSnapshot result = parser.parse(raw, SAMPLE_TIME, 300);
        assertEquals(ParseStatus.PARSE_INCOMPLETE, result.getStatus());
        assertTrue(result.getReason().contains("当前价格"));
    }

    @Test
    @DisplayName("超过 max-age-sec：STALE")
    void staleSnapshotShouldBeStale() {
        ParsedSnapshot result = parser.parse(REAL_SAMPLE, SAMPLE_TIME.plusMinutes(6), 300);
        assertEquals(ParseStatus.STALE, result.getStatus());
        assertFalse(result.isExecutable());
    }

    @Test
    @DisplayName("持仓数量为 0：PARSED 且空持仓（用于 CLOSE_ALL）")
    void emptySnapshotShouldBeParsed() {
        String raw = "熬鹰当前全部持仓\n持仓数量：0\n更新时间：2026-12-03 09:55:28 UTC+8";
        ParsedSnapshot result = parser.parse(raw, SAMPLE_TIME, 300);
        assertEquals(ParseStatus.PARSED, result.getStatus(), result.getReason());
        assertEquals(Integer.valueOf(0), result.getExpectedCount());
        assertTrue(result.getPositions().isEmpty());
    }

    @Test
    @DisplayName("多持仓快照：逐条解析，汇总区不被当作持仓")
    void multiPositionSnapshotShouldParseAll() {
        String raw = "熬鹰当前全部持仓\n"
                + "持仓数量：2\n"
                + "1. 币种：BTCUSDT 永续 | 逐仓 | 3x\n"
                + "方向：做多 🟩\n"
                + "持仓量：0.5 BTC\n"
                + "开仓均价：60000 USDT\n"
                + "当前价格：61000 USDT\n"
                + "2. 币种：ETHUSDT 永续 | 全仓 | 2x\n"
                + "方向：做空 🟥\n"
                + "持仓量：10 ETH\n"
                + "开仓均价：3000 USDT\n"
                + "当前价格：2900 USDT\n"
                + "总保证金：1000 USDT\n"
                + "总浮动收益：100 USDT\n"
                + "更新时间：2026-12-03 09:55:28 UTC+8";
        ParsedSnapshot result = parser.parse(raw, SAMPLE_TIME, 300);
        assertEquals(ParseStatus.PARSED, result.getStatus(), result.getReason());
        assertEquals(2, result.getPositions().size());
        assertEquals("BTCUSDT", result.getPositions().get(0).getSymbol());
        assertEquals("LONG", result.getPositions().get(0).getDirection());
        assertEquals("isolated", result.getPositions().get(0).getMarginMode());
        assertEquals("ETHUSDT", result.getPositions().get(1).getSymbol());
        assertEquals("SHORT", result.getPositions().get(1).getDirection());
    }
}
