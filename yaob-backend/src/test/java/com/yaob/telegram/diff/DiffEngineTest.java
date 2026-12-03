package com.yaob.telegram.diff;

import com.yaob.telegram.parser.ParseStatus;
import com.yaob.telegram.parser.ParsedPosition;
import com.yaob.telegram.parser.ParsedSnapshot;
import com.yaob.telegram.parser.SnapshotParserService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.yaob.telegram.diff.DiffEngine.ACTION_CLOSE;
import static com.yaob.telegram.diff.DiffEngine.ACTION_CLOSE_ALL;
import static com.yaob.telegram.diff.DiffEngine.ACTION_HOLD;
import static com.yaob.telegram.diff.DiffEngine.ACTION_OPEN;
import static com.yaob.telegram.diff.DiffEngine.ACTION_REVERSE;
import static com.yaob.telegram.diff.DiffEngine.REASON_CURRENT_ONLY;
import static com.yaob.telegram.diff.DiffEngine.REASON_EMPTY_TARGET;
import static com.yaob.telegram.diff.DiffEngine.REASON_OPPOSITE_DIRECTION;
import static com.yaob.telegram.diff.DiffEngine.REASON_SAME_KEY;
import static com.yaob.telegram.diff.DiffEngine.REASON_TARGET_ONLY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * D4 差异引擎单测：动作语义、空目标、多持仓、乱序输入、真实样本。
 */
class DiffEngineTest {

    /** 需求文档第 7 章真实消息；更新时间 2026-12-03 09:55:28 UTC+8 */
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

    private static final LocalDateTime SAMPLE_TIME = LocalDateTime.of(2026, 12, 3, 9, 55, 28);

    @Test
    @DisplayName("OPEN / HOLD / REVERSE / CLOSE 同批产出且字段正确")
    void shouldProduceOpenHoldCloseAndReverse() {
        List<ParsedPosition> target = Arrays.asList(
                target("BTCUSDT", "LONG", "0.5", "61000", 3),
                target("ETHUSDT", "LONG", "10", "2900", 2),
                target("SOLUSDT", "LONG", "7", "150", 5));

        List<CurrentPosition> current = Arrays.asList(
                current("BTCUSDT", "LONG", "0.4", "db"),
                current("ETHUSDT", "SHORT", "11", "exchange"),
                current("ADAUSDT", "LONG", "100", "db"));

        List<SyncAction> actions = DiffEngine.diff(target, current);

        assertEquals(4, actions.size());
        assertAction(actions.get(0), ACTION_CLOSE, "ADAUSDT", "LONG", "100", null, null, REASON_CURRENT_ONLY);
        assertAction(actions.get(1), ACTION_HOLD, "BTCUSDT", "LONG", "0.5", 3, "61000", REASON_SAME_KEY);
        assertAction(actions.get(2), ACTION_REVERSE, "ETHUSDT", "LONG", "10", 2, "2900", REASON_OPPOSITE_DIRECTION);
        assertAction(actions.get(3), ACTION_OPEN, "SOLUSDT", "LONG", "7", 5, "150", REASON_TARGET_ONLY);
        assertThrows(UnsupportedOperationException.class, () -> actions.add(actions.get(0)));
    }

    @Test
    @DisplayName("空目标且当前非空：只产出一条 CLOSE_ALL；两边皆空：空动作")
    void emptyTargetShouldProduceSingleCloseAll() {
        List<CurrentPosition> current = Arrays.asList(
                current("BTCUSDT", "LONG", "0.5", "db"),
                current("ETHUSDT", "SHORT", "10", "exchange"));

        List<SyncAction> actions = DiffEngine.diff(Collections.emptyList(), current);

        assertEquals(1, actions.size());
        SyncAction closeAll = actions.get(0);
        assertEquals(ACTION_CLOSE_ALL, closeAll.getAction());
        assertNull(closeAll.getSymbol());
        assertNull(closeAll.getDirection());
        assertNull(closeAll.getPlanQty());
        assertNull(closeAll.getLeverage());
        assertNull(closeAll.getCurrentPrice());
        assertEquals(REASON_EMPTY_TARGET, closeAll.getReason());

        assertTrue(DiffEngine.diff(Collections.emptyList(), Collections.emptyList()).isEmpty());
        assertTrue(DiffEngine.diff(null, Collections.emptyList()).isEmpty());
    }

    @Test
    @DisplayName("多持仓 + 乱序输入：输出稳定且不修改入参")
    void shuffledMultiPositionInputShouldProduceDeterministicActions() {
        List<ParsedPosition> target = new ArrayList<>(Arrays.asList(
                target("XRPUSDT", "SHORT", "200", "2.2", 4),
                target("BTCUSDT", "LONG", "0.5", "61000", 3),
                target("ETHUSDT", "SHORT", "10", "2900", 2),
                target("DOGEUSDT", "LONG", "3000", "0.15", 5)));
        List<CurrentPosition> current = new ArrayList<>(Arrays.asList(
                current("ETHUSDT", "LONG", "12", "exchange"),
                current("BTCUSDT", "LONG", "0.4", "db"),
                current("ADAUSDT", "LONG", "100", "db"),
                current("XRPUSDT", "SHORT", "180", "exchange")));

        List<ParsedPosition> originalTarget = new ArrayList<>(target);
        List<CurrentPosition> originalCurrent = new ArrayList<>(current);
        List<SyncAction> actions = DiffEngine.diff(target, current);

        assertEquals(5, actions.size());
        assertAction(actions.get(0), ACTION_CLOSE, "ADAUSDT", "LONG", "100", null, null, REASON_CURRENT_ONLY);
        assertAction(actions.get(1), ACTION_HOLD, "BTCUSDT", "LONG", "0.5", 3, "61000", REASON_SAME_KEY);
        assertAction(actions.get(2), ACTION_OPEN, "DOGEUSDT", "LONG", "3000", 5, "0.15", REASON_TARGET_ONLY);
        assertAction(actions.get(3), ACTION_REVERSE, "ETHUSDT", "SHORT", "10", 2, "2900", REASON_OPPOSITE_DIRECTION);
        assertAction(actions.get(4), ACTION_HOLD, "XRPUSDT", "SHORT", "200", 4, "2.2", REASON_SAME_KEY);
        assertEquals(originalTarget, target);
        assertEquals(originalCurrent, current);

        Collections.reverse(target);
        Collections.reverse(current);
        assertEquals(actions, DiffEngine.diff(target, current));
    }

    @Test
    @DisplayName("真实样本 ParsedSnapshot 经 toActions 产出 HOLD")
    void realSnapshotShouldProduceHoldViaToActions() {
        ParsedSnapshot snapshot = new SnapshotParserService().parse(REAL_SAMPLE, SAMPLE_TIME, 300);
        assertEquals(ParseStatus.PARSED, snapshot.getStatus(), snapshot.getReason());
        assertTrue(snapshot.isExecutable());

        List<SyncAction> actions = DiffEngine.toActions(snapshot,
                Collections.singletonList(current("ANTUSDT", "SHORT", "7000", "exchange")));

        assertEquals(1, actions.size());
        assertAction(actions.get(0), ACTION_HOLD, "ANTUSDT", "SHORT", "8095.24", 2, "112.57", REASON_SAME_KEY);
    }

    @Test
    @DisplayName("真实样本：当前为反向持仓时产出 REVERSE")
    void realSnapshotShouldProduceReverseForOppositeCurrent() {
        ParsedSnapshot snapshot = new SnapshotParserService().parse(REAL_SAMPLE, SAMPLE_TIME, 300);

        List<SyncAction> actions = DiffEngine.toActions(snapshot,
                Collections.singletonList(current("ANTUSDT", "LONG", "7000", "exchange")));

        assertEquals(1, actions.size());
        assertAction(actions.get(0), ACTION_REVERSE, "ANTUSDT", "SHORT", "8095.24", 2, "112.57",
                REASON_OPPOSITE_DIRECTION);
    }

    private static ParsedPosition target(String symbol, String direction, String qty,
                                         String currentPrice, Integer leverage) {
        return new ParsedPosition(symbol, direction, new BigDecimal(qty),
                new BigDecimal("0"), new BigDecimal(currentPrice), leverage, "cross");
    }

    private static CurrentPosition current(String symbol, String direction, String qty, String source) {
        return new CurrentPosition(symbol, direction, new BigDecimal(qty), source);
    }

    private static void assertAction(SyncAction actual, String action, String symbol, String direction,
                                     String qty, Integer leverage, String currentPrice, String reason) {
        assertEquals(action, actual.getAction());
        assertEquals(symbol, actual.getSymbol());
        assertEquals(direction, actual.getDirection());
        assertEquals(new BigDecimal(qty), actual.getPlanQty());
        assertEquals(leverage, actual.getLeverage());
        if (currentPrice == null) {
            assertNull(actual.getCurrentPrice());
        } else {
            assertEquals(new BigDecimal(currentPrice), actual.getCurrentPrice());
        }
        assertEquals(reason, actual.getReason());
    }
}
