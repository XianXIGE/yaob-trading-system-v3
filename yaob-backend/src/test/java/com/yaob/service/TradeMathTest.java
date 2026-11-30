package com.yaob.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TradeMath 纯静态计算工具的单元测试（JUnit 5 / Jupiter）。
 *
 * <p>运行方式（在装有 Maven 的构建机上执行，pom.xml 已含 spring-boot-starter-test）：
 * <pre>
 *   cd yaob-backend
 *   mvn -Dtest=TradeMathTest test
 * </pre>
 * 当前开发环境无 Maven 且仅有 JDK 1.8，本文件无法在本地编译/执行，需在上述环境验证。
 */
class TradeMathTest {

    private static final double EPS = 1e-9;

    /** 构造 Only-收盘价有意义的 K 线数组：第 5 个字段（index 4）为收盘价。 */
    private static JsonNode klines(double... closes) {
        ArrayNode arr = JsonNodeFactory.instance.arrayNode();
        for (double c : closes) {
            ArrayNode row = JsonNodeFactory.instance.arrayNode();
            row.add(0);
            row.add(0);
            row.add(0);
            row.add(0);
            row.add(c); // index 4 = 收盘价
            arr.add(row);
        }
        return arr;
    }

    @Test
    @DisplayName("pct: 正常涨跌幅、基准为 0、负数变动")
    void pctShouldHandleNormalZeroAndNegative() {
        assertEquals(10.0, TradeMath.pct(110.0, 100.0), EPS, "上涨 10%");
        assertEquals(-5.0, TradeMath.pct(95.0, 100.0), EPS, "下跌 5%");
        assertEquals(30.38, TradeMath.pct(130.38, 100.0), EPS, "涨幅 30.38%");
        assertEquals(0.0, TradeMath.pct(123.0, 0.0), EPS, "基准为 0 时约定返回 0");
    }

    @Test
    @DisplayName("atr: 已知 TR 序列的 Wilder 平滑 ATR")
    void atrShouldUseWilderSmoothing() {
        // TR: i=0 -> max(10-8, |10-9|, |8-9|)=2
        //     i=1 -> max(12-9, |12-9|, |9-9|)=3
        //     i=2 -> max(13-11,|13-11|,|11-11|)=2
        // period=2: seed=(2+3)/2=2.5; 下一根=(2.5*1+2)/2=2.25
        double[] highs = {10.0, 12.0, 13.0};
        double[] lows = {8.0, 9.0, 11.0};
        double[] closes = {9.0, 11.0, 12.0};

        double[] atr = TradeMath.atr(highs, lows, closes, 2);

        assertEquals(3, atr.length, "输出长度应等于 K 线根数");
        assertEquals(0.0, atr[0], EPS, "种子期之前应为 0");
        assertEquals(2.5, atr[1], EPS, "种子 ATR");
        assertEquals(2.25, atr[2], EPS, "Wilder 平滑后的 ATR");
        assertEquals(2.25, TradeMath.atrLast(highs, lows, closes, 2, -1.0), EPS, "atrLast 应返回最新值");
    }

    @Test
    @DisplayName("atr: 样本不足与空输入返回全 0")
    void atrShouldReturnZerosWhenSampleInsufficient() {
        double[] atr = TradeMath.atr(new double[]{1.0}, new double[]{0.0}, new double[]{1.0}, 14);
        assertEquals(1, atr.length);
        assertEquals(0.0, atr[0], EPS);

        double[] empty = TradeMath.atr(new double[0], new double[0], new double[0], 14);
        assertEquals(0, empty.length);
        assertEquals(-1.0, TradeMath.atrLast(new double[0], new double[0], new double[0], 14, -1.0), EPS);
    }

    @Test
    @DisplayName("emaVal: 空数组边界不抛异常（依赖引擎组补充判空）")
    void emaValShouldNotThrowOnEmptyArray() {
        assertDoesNotThrow(() -> {
            TradeMath.emaVal(new double[0], 20);
        }, "空收盘价数组应被判空保护，不得抛 ArrayIndexOutOfBoundsException");
    }

    @Test
    @DisplayName("emaVal: 普通序列计算")
    void emaValShouldComputeForNormalSeries() {
        // 恒定序列无论种子如何取值，EMA 结果均为该常数。
        double[] flat = {100.0, 100.0, 100.0, 100.0, 100.0};
        assertEquals(100.0, TradeMath.emaVal(flat, 3), EPS);

        double[] rises = {10.0, 20.0, 30.0, 40.0};
        double ema = TradeMath.emaVal(rises, 2);
        assertTrue(ema > 10.0 && ema <= 40.0, "EMA 应落在序列首尾值之间");
    }

    @Test
    @DisplayName("calcRSI: 全涨=100、全跌=0、样本不足=50、混合序列")
    void calcRSIShouldHandleAllCases() {
        double[] up = new double[15];
        double[] down = new double[15];
        for (int i = 0; i < 15; i++) {
            up[i] = 100.0 + i;
            down[i] = 100.0 - i;
        }
        assertEquals(100.0, TradeMath.calcRSI(klines(up), 14), EPS, "全涨 RSI=100");
        assertEquals(0.0, TradeMath.calcRSI(klines(down), 14), EPS, "全跌 RSI=0");

        assertEquals(50.0, TradeMath.calcRSI(klines(new double[]{100, 101, 102, 103, 104}), 14), EPS,
                "样本不足 period+1 时返回中性值 50");
        assertEquals(50.0, TradeMath.calcRSI(null, 14), EPS, "空 K 线返回中性值 50");

        // 3 个周期内 +1/+1/-1：avgGain=2/3, avgLoss=1/3, RS=2, RSI=100-100/3
        assertEquals(100.0 - 100.0 / 3.0, TradeMath.calcRSI(klines(100, 101, 102, 101), 3), EPS);
    }

    @Test
    @DisplayName("normSymbol / rawSymbol: 交易对格式互转")
    void symbolFormatConversionShouldWork() {
        assertEquals("BTC/USDT", TradeMath.normSymbol("BTCUSDT"));
        assertEquals("ETH/USDT", TradeMath.normSymbol("ETHUSDT"));
        assertEquals("BTC", TradeMath.normSymbol("BTC"), "非 USDT 交易对保持原样");
        assertNull(TradeMath.normSymbol(null));

        assertEquals("BTCUSDT", TradeMath.rawSymbol("BTC/USDT"));
        assertEquals("BTCUSDT", TradeMath.rawSymbol("btcusdt"), "统一转大写");
        assertEquals("ETHUSDT", TradeMath.rawSymbol("ETH/USDT"));
        assertNull(TradeMath.rawSymbol(null));
    }

    @Test
    @DisplayName("marketState: 趋势/震荡/避险三态及阈值边界")
    void marketStateShouldClassifyThreeStates() {
        assertEquals("RISK_OFF", TradeMath.marketState(0.09, 0.08, 0.02), "高于高阈值 -> 避险");
        assertEquals("SIDEWAYS", TradeMath.marketState(0.01, 0.08, 0.02), "低于低阈值 -> 震荡");
        assertEquals("TREND", TradeMath.marketState(0.05, 0.08, 0.02), "中间区间 -> 趋势");

        assertEquals("RISK_OFF", TradeMath.marketState(0.08, 0.08, 0.02), "等于高阈值算避险（>=）");
        assertEquals("SIDEWAYS", TradeMath.marketState(0.02, 0.08, 0.02), "等于低阈值算震荡（<=）");
    }
}
