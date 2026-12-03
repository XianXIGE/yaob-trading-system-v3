package com.yaob.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.yaob.entity.BacktestResult;
import com.yaob.entity.MarketData;
import com.yaob.mapper.BacktestResultMapper;
import com.yaob.mapper.MarketDataMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.yaob.service.TradeMath.*;

/**
 * 回测通道 Runner（P0-1 回测/实盘双通道）。
 * <p>
 * 复用与实盘完全一致的 StrategyDetectorService.check()（无状态纯函数），
 * 对已落库的 market_data K线做历史回放，模拟"每根K线收盘时检测信号 → 按参数止盈止损平仓"，
 * 统计胜率/盈亏比/最大回撤，写入 backtest_results 表。
 * <p>
 * 关键设计：回测与实盘共用同一信号函数，保证"回测得过的结论"在实盘可复现；
 * 与实盘 trade_history 形成对照。样本建议 ≥3个月（分析师要求，日内/短时策略至少用分钟级）。
 */
@Slf4j
@Service
public class BacktestRunner {

    @Autowired
    private MarketDataMapper marketDataMapper;
    @Autowired
    private BacktestResultMapper backtestResultMapper;
    @Autowired
    private UserService userService;
    @Autowired
    private StrategyDetectorService strategyDetector;
    @Autowired
    private ObjectMapper objectMapper;

    /** 单笔开仓保证金(美元)，用于把收益率换算为金额（回测用模拟口径） */
    private static final double BT_MARGIN = 5.0;
    /** 注入策略的历史K线最多保留根数(覆盖各策略最大回看需求, 同时限制回放内存/耗时) */
    private static final int MAX_OVERRIDE_BARS = 200;

    /**
     * 对单个标的单策略执行一次回测。
     *
     * @param userId   用户ID（取其策略参数，与实盘配置对齐）
     * @param strategy 策略 key（A-H）
     * @param symbol   标的交易对（币安全原始格式，如 ANTHROPICUSDT）
     * @param interval K线周期（使用 market_data 已落库的周期）
     * @param startTs  回测起始时间戳(epoch ms)
     * @param endTs    回测结束时间戳(epoch ms)
     * @param slippagePct 假设往返滑点(%)，计入成本
     */
    public BacktestResult run(Long userId, String strategy, String symbol, String interval,
                              long startTs, long endTs, double slippagePct) {
        String sk = strategy.toUpperCase();
        BacktestResult r = new BacktestResult();
        // 数据隔离：归属当前用户，/results 与 /compare 均按此字段过滤（见 BacktestController）
        r.setUserId(userId);
        r.setStrategy(sk);
        r.setSymbol(symbol);
        r.setInterval(interval);
        r.setStartTs(startTs);
        r.setEndTs(endTs);
        r.setSlippagePct(BigDecimal.valueOf(slippagePct));
        r.setStatus("RUNNING");
        r.setCreatedAt(LocalDateTime.now());
        backtestResultMapper.insert(r);

        // 策略参数（与实盘同一来源）
        Map<String, Map<String, Object>> params = userService.getStrategyParams(userId);
        Map<String, Object> p = params.get(sk);
        if (p == null) {
            r.setStatus("FAILED");
            backtestResultMapper.updateById(r);
            return r;
        }

        // 拉取落库K线
        List<MarketData> bars = marketDataMapper.queryRange(symbol, interval, startTs, endTs);
        List<MarketData> closes = bars;
        int n = closes.size();
        if (n < 60) {
            log.warn("[backtest] {} {} {} 样本不足({}根<60), 跳过", sk, symbol, interval, n);
            r.setStatus("FAILED");
            backtestResultMapper.updateById(r);
            return r;
        }

        try {
            double openPosPrice = 0;
            String dir = null;           // 当前持仓方向(LONG/SHORT)
            int totalSignals = 0;
            double equity = 0, peakEquity = 0, maxDrawdown = 0;
            int totalTrades = 0, winTrades = 0, loseTrades = 0;
            double sumPnl = 0, sumWin = 0, sumLose = 0;
            List<Double> pnlSeries = new ArrayList<>();

            // [C5-2 修复] 统一百分数口径：tp_ratio/sl_ratio 本身就是百分数(如 +800 / -20)，
            //   pnlRatio 来自 TradeMath.pct() 也是百分数(涨10%返回10)，二者必须同量纲直接比较。
            //   原先 /100 使 tpMult=8.0，导致“涨8%就止盈、跌0.2%就止损”，回测结论完全失真。
            // 已知口径差异(保留不强行统一)：实盘 A-F 的 pnlRatio 是保证金收益率 pnl/mg*100(带杠杆)，
            //   回测用价格变动百分比且不含杠杆；G/H 动态参考位回测亦按价格口径。此为回测固有局限，
            //   解读回测收益时须注意与实盘杠杆收益不可直接等同。
            double tpMult = getParamDouble(p, "tp_ratio");   // 如 800(%)
            double slMult = getParamDouble(p, "sl_ratio");   // 如 -20(%)

            // [回测可信性] 预加载BTC 4h历史K线，供策略大盘过滤器使用：
            //   isBtcBullish(override) 只读覆盖数据，绝不触发 refreshBtcTrend() 拉实时4h K线(未来函数)。
            List<JsonNode> btc4hList = null;
            try {
                List<MarketData> btcBars = marketDataMapper.queryRange("BTCUSDT", "4h", startTs, endTs);
                if (btcBars != null && !btcBars.isEmpty()) {
                    ArrayNode arr = toKlines(btcBars, btcBars.size() - 1, "4h");
                    btc4hList = new ArrayList<>();
                    for (JsonNode node : arr) btc4hList.add(node);
                }
            } catch (Exception e) {
                log.warn("[backtest] {} BTC历史K线预加载失败, 大盘过滤器退中性默认: {}", sk, e.getMessage());
            }
            int btcPtr = 0;

            // 逐K线回放：用"截至当前根"的K线构造 tick，调用与实盘一致的信号函数
            for (int i = 59; i < n; i++) {   // 至少需要60根起步，保证EMA等指标有种子
                MarketData bar = bars.get(i);
                Map<String, Object> tick = new HashMap<>();
                tick.put("symbol", symbol);
                tick.put("lastPrice", bar.getClose().doubleValue());
                tick.put("openPrice", bars.get(i - 1).getClose().doubleValue());
                tick.put("highPrice", bar.getHigh().doubleValue());
                tick.put("lowPrice", bar.getLow().doubleValue());
                tick.put("quoteVolume", bar.getQuoteVolume() == null ? 0 : bar.getQuoteVolume().doubleValue());
                tick.put("priceChangePercent", pct(bar.getClose().doubleValue(), bars.get(i - 1).getClose().doubleValue()));

                // 简化 tick 内的前收盘价/高点（信号依赖的字段以真实K线填充）
                tick.put("open", bars.get(i - 1).getClose().doubleValue());

                // 1) 若已持仓，先判断止盈止损（模拟平仓）
                if (dir != null) {
                    double last = bar.getClose().doubleValue();
                    double pnlRatio = dir.equals("LONG")
                            ? pct(last, openPosPrice) : pct(openPosPrice, last);
                    boolean close = shouldClosePosition(pnlRatio, tpMult, slMult);
                    if (close) {
                        double pnl = BT_MARGIN * pnlRatio / 100.0 - BT_MARGIN * slippagePct / 100.0;
                        equity += pnl;
                        peakEquity = Math.max(peakEquity, equity);
                        maxDrawdown = Math.max(maxDrawdown, peakEquity > 0 ? (peakEquity - equity) / peakEquity * 100 : 0);
                        totalTrades++;
                        if (pnl > 0) { winTrades++; sumWin += pnl; } else { loseTrades++; sumLose += pnl; }
                        sumPnl += pnl;
                        dir = null;
                    }
                }

                // 2) 空仓则检测信号（与实盘同一 check()，但注入"截至当前根"的历史K线）
                if (dir == null) {
                    // 推进BTC历史指针：只纳入开盘时间 <= 当前根的K线，严格无未来数据
                    long curOpen = bar.getOpenTime() == null ? 0L : bar.getOpenTime();
                    if (btc4hList != null) {
                        while (btcPtr < btc4hList.size()
                                && btc4hList.get(btcPtr).get(0).asLong() <= curOpen) {
                            btcPtr++;
                        }
                    }
                    Map<String, JsonNode> klinesOverride = buildKlineOverrides(bars, i, btc4hList, btcPtr);
                    Map<String, Object> sig;
                    try {
                        sig = strategyDetector.check(sk, symbol, tick, p, klinesOverride);
                    } catch (Exception e) {
                        sig = null;
                    }
                    if (sig != null) {
                        totalSignals++;
                        openPosPrice = bar.getClose().doubleValue();
                        dir = (String) sig.get("direction");
                    }
                }
            }

            // 写结果
            double winRate = totalTrades > 0 ? (double) winTrades / totalTrades : 0;
            double avgWin = winTrades > 0 ? sumWin / winTrades : 0;
            double avgLose = loseTrades > 0 ? sumLose / loseTrades : 0;
            // [L3修复] NaN 检查必须在 BigDecimal.valueOf 之前：valueOf(NaN) 会直接抛 NumberFormatException，
            //   写在后面的兜底根本没机会执行(实测 0/0 产生的 NaN 会中断整轮回测写库)。
            if (avgWin != avgWin) avgWin = 0;   // NaN 兜底
            if (avgLose != avgLose) avgLose = 0;

            r.setTotalSignals(totalSignals);
            r.setTotalTrades(totalTrades);
            r.setWinTrades(winTrades);
            r.setLoseTrades(loseTrades);
            r.setWinRate(BigDecimal.valueOf(winRate).setScale(4, RoundingMode.HALF_UP));
            r.setTotalPnl(BigDecimal.valueOf(sumPnl));
            r.setMaxDrawdown(BigDecimal.valueOf(maxDrawdown).setScale(4, RoundingMode.HALF_UP));
            r.setAvgWin(BigDecimal.valueOf(avgWin));
            r.setAvgLose(BigDecimal.valueOf(avgLose));
            r.setParamsJson(objectMapper.writeValueAsString(p));
            r.setSharpe(BigDecimal.ZERO); // 日频Sharpe需日收益序列，回测交互入口计算，此处占位
            r.setStatus("COMPLETED");
            backtestResultMapper.updateById(r);

            log.info("[backtest] {} {} {} 完成: 信号{} 成交{} 胜率{}% 盈亏{}U 回撤{}%",
                    sk, symbol, interval, totalSignals, totalTrades,
                    String.format("%.1f", winRate * 100),
                    String.format("%.2f", sumPnl), String.format("%.2f", maxDrawdown));
            return r;

        } catch (Exception e) {
            log.error("[backtest] {} {} {} 回测异常: {}", sk, symbol, interval, e.getMessage());
            r.setStatus("FAILED");
            backtestResultMapper.updateById(r);
            return r;
        }
    }

    /**
     * [C5-2] 止盈止损判定（纯函数，供回测与单测共用）。
     * 口径统一：pnlRatio 来自 TradeMath.pct() 为百分数（涨10%返回10）；
     * tpRatio / slRatio 来自策略参数亦为百分数（如 800 / -20），三者直接比较，
     * 不得再对阈值做 /100 或 ×100 换算，否则涨 8% 即触发 tp=800 的止盈。
     */
    static boolean shouldClosePosition(double pnlRatio, double tpRatio, double slRatio) {
        if (slRatio < 0 && pnlRatio <= slRatio) return true;
        return tpRatio > 0 && pnlRatio >= tpRatio;
    }

    // ==================== 回测历史K线注入（消除未来函数）====================

    /**
     * 构造"截至 endIdx(含)"的历史K线覆盖 Map，供 StrategyDetectorService 5参 check 注入。
     * key 同时支持 "SYMBOL:INTERVAL" 与单独 "INTERVAL" 两种索引形式。
     */
    private Map<String, JsonNode> buildKlineOverrides(List<MarketData> bars, int endIdx,
                                                       List<JsonNode> btc4hAll, int btcPtr) {
        Map<String, JsonNode> ov = new HashMap<>();
        for (String iv : new String[]{"1m", "1h", "4h", "1d"}) {
            ov.put(iv, toKlines(bars, endIdx, iv));
        }
        if (btc4hAll != null && btcPtr > 0) {
            ArrayNode arr = objectMapper.createArrayNode();
            int from = Math.max(0, btcPtr - MAX_OVERRIDE_BARS);
            for (int j = from; j < btcPtr; j++) arr.add(btc4hAll.get(j));
            ov.put("BTCUSDT:4h", arr);
        }
        return ov;
    }

    /**
     * 把 bars[0..endIdx] 按目标周期聚合为 Binance klines 数组格式：
     *   [openTime, open, high, low, close, volume, closeTime, quoteVolume]
     * 策略检测内部使用下标 1/2/3/4/5/7（开高低收/量/额），与此格式兼容。
     * 目标周期 >= 基础周期时按时间桶聚合；目标周期 < 基础周期时退化为原始根
     * （信息粒度不足但仍严格历史，不引入未来数据）。
     */
    private ArrayNode toKlines(List<MarketData> bars, int endIdx, String targetIv) {
        ArrayNode arr = objectMapper.createArrayNode();
        long targetMs = intervalMs(targetIv);
        long bucket = Long.MIN_VALUE;
        long bucketOpen = 0;
        double o = 0, h = 0, l = 0, c = 0, v = 0, qv = 0;
        for (int i = 0; i <= endIdx; i++) {
            MarketData b = bars.get(i);
            if (b == null || b.getOpenTime() == null) continue;
            long ot = b.getOpenTime();
            long bk = Math.floorDiv(ot, targetMs);
            double hi = b.getHigh() == null ? 0 : b.getHigh().doubleValue();
            double lo = b.getLow() == null ? 0 : b.getLow().doubleValue();
            double cl = b.getClose() == null ? 0 : b.getClose().doubleValue();
            double op = b.getOpen() == null ? cl : b.getOpen().doubleValue();
            double vol = b.getVolume() == null ? 0 : b.getVolume().doubleValue();
            double qvol = b.getQuoteVolume() == null ? 0 : b.getQuoteVolume().doubleValue();
            if (bk != bucket) {
                if (bucket != Long.MIN_VALUE) addKline(arr, bucketOpen, targetMs, o, h, l, c, v, qv);
                bucket = bk;
                bucketOpen = ot;
                o = op; h = hi; l = lo; c = cl; v = vol; qv = qvol;
            } else {
                if (hi > h) h = hi;
                if (lo < l) l = lo;
                c = cl;
                v += vol;
                qv += qvol;
            }
        }
        if (bucket != Long.MIN_VALUE) addKline(arr, bucketOpen, targetMs, o, h, l, c, v, qv);
        if (arr.size() <= MAX_OVERRIDE_BARS) return arr;
        ArrayNode trimmed = objectMapper.createArrayNode();
        for (int i = arr.size() - MAX_OVERRIDE_BARS; i < arr.size(); i++) trimmed.add(arr.get(i));
        return trimmed;
    }

    private static void addKline(ArrayNode arr, long openTime, long spanMs,
                                 double o, double h, double l, double c, double v, double qv) {
        ArrayNode k = arr.addArray();
        k.add(openTime);
        k.add(o);
        k.add(h);
        k.add(l);
        k.add(c);
        k.add(v);
        k.add(openTime + spanMs - 1);
        k.add(qv);
    }

    private static long intervalMs(String iv) {
        return switch (iv) {
            case "1m" -> 60_000L;
            case "5m" -> 300_000L;
            case "15m" -> 900_000L;
            case "1h" -> 3_600_000L;
            case "4h" -> 14_400_000L;
            case "1d" -> 86_400_000L;
            default -> 60_000L;
        };
    }
}
