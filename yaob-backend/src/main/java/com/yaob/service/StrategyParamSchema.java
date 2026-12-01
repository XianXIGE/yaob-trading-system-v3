package com.yaob.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 策略参数元数据与校验规则 —— 单一数据源。
 *
 * <h3>为什么需要这个类</h3>
 * 修复前存在三处不一致：
 * <ol>
 *   <li>前端 {@code el-input-number} 只有零星 min、完全没有 max（实际是 -Infinity），
 *       任何值都能填进表单；</li>
 *   <li>后端 {@code saveStrategyParams} 不做任何校验，原样写库；</li>
 *   <li>运行时 {@code TradeEngineService} 发现非法值时<b>静默替换</b>
 *       （sl=-86 → -2.5，tp<=0 → +8），导致「界面显示的止损」与「实际执行的止损」不是同一个数，
 *       而且被替换出来的值本身也可能是错的（-2.5% 对趋势策略过窄，必然被反复扫损）。</li>
 * </ol>
 *
 * <h3>设计原则</h3>
 * <ul>
 *   <li>一个参数只在本类定义一次，前后端共用同一套区间（前端 paramDefs 与本文档对齐）；</li>
 *   <li>越界一律<b>拒绝保存</b>，不做静默纠正；</li>
 *   <li>区间之外的「数学不可达」单独检查（见 {@link #reachability}），
 *       因为这类值格式合法、却永远不可能触发；</li>
 *   <li>自定义策略（A-Z 中非内置字母）的自定义参数若无定义则放行，保留扩展性。</li>
 * </ul>
 */
public final class StrategyParamSchema {

    private StrategyParamSchema() {
    }

    /**
     * 单个参数定义。
     *
     * @param key     参数名（JSON 里的 key）
     * @param label   界面显示名
     * @param unit    单位（%、USDT、天、根…），无单位传空串
     * @param min     允许的最小值（含）
     * @param max     允许的最大值（含）
     * @param step    输入步长
     * @param integer 是否必须为整数
     * @param hint    越界时展示给用户的原因说明
     */
    public record ParamDef(String key, String label, String unit,
                           double min, double max, double step,
                           boolean integer, String hint) {
    }

    private static ParamDef def(String key, String label, String unit,
                                double min, double max, String hint) {
        return new ParamDef(key, label, unit, min, max, 1, false, hint);
    }

    private static ParamDef intDef(String key, String label, String unit,
                                   double min, double max, String hint) {
        return new ParamDef(key, label, unit, min, max, 1, true, hint);
    }

    // ==================================================================
    // 通用参数（A-H 所有策略共有）
    // ==================================================================
    private static final Map<String, ParamDef> COMMON = new LinkedHashMap<>();

    static {
        // 注意：tp_ratio / sl_ratio 的口径是「保证金收益率（含杠杆）」，
        // 不是价格涨跌幅。做空 5x 下价格归零最多赚 500%，这个上限见 reachability()。
        COMMON.put("tp_ratio", def("tp_ratio", "止盈比例(保证金收益率)", "%", 0.1, 2000,
                "止盈必须为正数。口径为保证金收益率（含杠杆），不是价格涨跌幅。"));
        COMMON.put("sl_ratio", def("sl_ratio", "止损比例", "%", -60, -0.1,
                "止损必须为负数，且不深于 -60%（5 倍杠杆下价格反向 12% 即耗尽保证金）。"));
        COMMON.put("vol_min", def("vol_min", "24h成交额下限", "USDT", 1_000_000L, 500_000_000L,
                "合理范围 100 万 ~ 5 亿 USDT；过低会引入流动性差的标的。"));
    }

    // ==================================================================
    // 策略专属参数
    // ==================================================================
    private static final Map<String, Map<String, ParamDef>> BY_STRATEGY = new LinkedHashMap<>();

    static {
        // ---- A：24h 涨幅区间做空 ----
        Map<String, ParamDef> a = new LinkedHashMap<>();
        a.put("lookback_days", intDef("lookback_days", "回看天数", "天", 1, 90,
                "1 ~ 90 天"));
        a.put("gain_min", def("gain_min", "涨幅下限", "%", 5, 200,
                "5% ~ 200%"));
        a.put("gain_max", def("gain_max", "涨幅上限", "%", 6, 500,
                "6% ~ 500%，且必须大于涨幅下限"));
        BY_STRATEGY.put("A", a);

        // ---- B：当日涨幅突破做空 ----
        Map<String, ParamDef> b = new LinkedHashMap<>();
        b.put("gain_threshold", def("gain_threshold", "涨幅阈值", "%", 5, 500,
                "5% ~ 500%"));
        BY_STRATEGY.put("B", b);

        // ---- C：高点回撤做多 ----
        Map<String, ParamDef> c = new LinkedHashMap<>();
        c.put("lookback_days", intDef("lookback_days", "回看天数", "天", 1, 30,
                "1 ~ 30 天"));
        // 上限放到 100（百分比本身的合法范围），>50 由 reachability() 以更贴切的文案拦截
        c.put("drop_threshold", def("drop_threshold", "回撤阈值", "%", 1, 100,
                "1% ~ 100%"));
        BY_STRATEGY.put("C", c);

        // ---- D：短时急涨做空 ----
        Map<String, ParamDef> d = new LinkedHashMap<>();
        d.put("window_minutes", intDef("window_minutes", "观察窗口", "分钟", 1, 240,
                "1 ~ 240 分钟"));
        d.put("gain_threshold", def("gain_threshold", "涨幅阈值", "%", 0.5, 50,
                "0.5% ~ 50%"));
        BY_STRATEGY.put("D", d);

        // ---- E：强趋势回踩做多 ----
        Map<String, ParamDef> e = new LinkedHashMap<>();
        e.put("gain_30d_min", def("gain_30d_min", "30天涨幅下限", "%", 10, 2000,
                "10% ~ 2000%"));
        e.put("ema_period", intDef("ema_period", "EMA周期", "根", 5, 200,
                "5 ~ 200 根"));
        e.put("pullback_min", def("pullback_min", "回调下限", "%", 1, 90,
                "1% ~ 90%，且必须小于回调上限"));
        e.put("pullback_max", def("pullback_max", "回调上限", "%", 2, 95,
                "2% ~ 95%，且必须大于回调下限"));
        e.put("fib_entry", def("fib_entry", "斐波那契入场位", "", 0.2, 0.9,
                "0.2 ~ 0.9 的小数（黄金分割填 0.618，不要填 61.8）"));
        e.put("volume_mult", def("volume_mult", "成交量放大倍数", "倍", 0.5, 10,
                "0.5 ~ 10 倍"));
        e.put("rsi_threshold", def("rsi_threshold", "RSI回升阈值", "", 10, 70,
                "10 ~ 70（RSI 标度为 0-100）"));
        BY_STRATEGY.put("E", e);

        // ---- F：斐波那契双向 ----
        Map<String, ParamDef> f = new LinkedHashMap<>();
        f.put("lookback_hours", intDef("lookback_hours", "回看小时", "小时", 1, 720,
                "1 ~ 720 小时"));
        f.put("fib_long", def("fib_long", "斐波那契做多", "", 0.3, 0.9,
                "0.3 ~ 0.9 的小数（填 0.618 而不是 61.8）"));
        f.put("fib_short", def("fib_short", "斐波那契做空", "", 0.1, 0.7,
                "0.1 ~ 0.7 的小数（填 0.382 而不是 38.2）"));
        f.put("tolerance_ratio", def("tolerance_ratio", "触及容差", "%", 0.5, 20,
                "单位是「整个区间的百分之几」。0.5 ~ 20；过小几乎不可能命中，过大等于取消过滤"));
        BY_STRATEGY.put("F", f);

        // ---- G：日内多空三重过滤 ----
        Map<String, ParamDef> g = new LinkedHashMap<>();
        g.put("ema_short", intDef("ema_short", "短EMA周期", "根", 3, 100,
                "3 ~ 100 根，且必须小于长EMA周期"));
        g.put("ema_long", intDef("ema_long", "长EMA周期", "根", 10, 300,
                "10 ~ 300 根，且必须大于短EMA周期"));
        g.put("vol_ratio_min", def("vol_ratio_min", "顺势最低量比", "倍", 0.5, 10,
                "0.5 ~ 10 倍"));
        g.put("rsi_oversold", def("rsi_oversold", "超跌RSI阈值", "", 5, 50,
                "5 ~ 50（RSI 标度为 0-100）"));
        g.put("wick_body_ratio", def("wick_body_ratio", "上影/实体比", "倍", 0.5, 10,
                "0.5 ~ 10 倍"));
        BY_STRATEGY.put("G", g);

        // ---- H：BTC/ETH 专属 ----
        Map<String, ParamDef> h = new LinkedHashMap<>();
        h.put("ema_short", intDef("ema_short", "4h分水岭EMA", "根", 3, 100,
                "3 ~ 100 根，且必须小于趋势EMA"));
        h.put("ema_long", intDef("ema_long", "4h趋势EMA", "根", 10, 300,
                "10 ~ 300 根，且必须大于分水岭EMA"));
        BY_STRATEGY.put("H", h);
    }

    /** 查找参数定义：先策略专属，再退回通用；都找不到返回 null（自定义参数放行）。 */
    public static ParamDef find(String strategy, String field) {
        Map<String, ParamDef> m = BY_STRATEGY.get(strategy.toUpperCase());
        if (m != null) {
            ParamDef d = m.get(field);
            if (d != null) {
                return d;
            }
        }
        return COMMON.get(field);
    }

    /** 某策略的全部可定义参数（供前端渲染 / 参数体检使用）。 */
    public static Map<String, ParamDef> fieldsOf(String strategy) {
        Map<String, ParamDef> merged = new LinkedHashMap<>(COMMON);
        Map<String, ParamDef> own = BY_STRATEGY.get(strategy.toUpperCase());
        if (own != null) {
            merged.putAll(own);
        }
        return merged;
    }

    /**
     * 校验结果。
     *
     * @param errors   致命错误，存在则拒绝保存
     * @param warnings 提醒项，允许保存但需告知用户
     */
    public record CheckResult(List<String> errors, List<String> warnings) {
        public boolean ok() {
            return errors.isEmpty();
        }
    }

    /**
     * 校验一组策略参数。
     *
     * @param strategy 策略字母 A-Z
     * @param params   参数 Map（来自前端 JSON）
     * @param leverage 当前用户杠杆，用于判定做空止盈可达性
     */
    public static CheckResult validate(String strategy, Map<String, Object> params, int leverage) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (params == null || params.isEmpty()) {
            return new CheckResult(errors, warnings);
        }
        String sk = strategy.toUpperCase();

        // 1) 字段级：类型 + 区间
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            String key = entry.getKey();
            // 元信息字段不参与数值校验
            if ("strategy_type".equals(key) || "description".equals(key)) {
                continue;
            }
            ParamDef d = find(sk, key);
            if (d == null) {
                continue; // 自定义策略的自定义参数：无定义即放行
            }
            Object raw = entry.getValue();
            if (raw == null) {
                errors.add(String.format("%s 策略「%s」不能为空", sk, d.label()));
                continue;
            }
            // 布尔开关（如 risk_escalation / need_btc_weak）不做区间校验
            if (raw instanceof Boolean) {
                continue;
            }
            double num;
            try {
                num = Double.parseDouble(String.valueOf(raw).trim());
            } catch (NumberFormatException ex) {
                errors.add(String.format("%s 策略「%s」必须是数字（当前值：%s）", sk, d.label(), raw));
                continue;
            }
            if (Double.isNaN(num) || Double.isInfinite(num)) {
                errors.add(String.format("%s 策略「%s」不是有效数字", sk, d.label()));
                continue;
            }
            if (d.integer() && Math.abs(num - Math.rint(num)) > 1e-9) {
                errors.add(String.format("%s 策略「%s」必须是整数（当前值：%s）", sk, d.label(), fmt(num)));
                continue;
            }
            if (num < d.min() || num > d.max()) {
                errors.add(String.format("%s 策略「%s」= %s%s 超出允许范围 [%s, %s]%s。%s",
                        sk, d.label(), fmt(num), d.unit(), fmt(d.min()), fmt(d.max()), d.unit(), d.hint()));
            }
        }

        errors.addAll(crossCheck(sk, params));
        errors.addAll(reachability(sk, params, leverage));
        warnings.addAll(softWarn(sk, params, leverage));
        return new CheckResult(errors, warnings);
    }

    // ------------------------------------------------------------------
    // 交叉校验：单个值都合法，组合起来是错的
    // ------------------------------------------------------------------
    private static List<String> crossCheck(String sk, Map<String, Object> p) {
        List<String> errs = new ArrayList<>();
        switch (sk) {
            case "A" -> {
                Double gmin = num(p, "gain_min");
                Double gmax = num(p, "gain_max");
                if (gmin != null && gmax != null && gmin >= gmax) {
                    errs.add(String.format("A 策略的涨幅下限(%s%%) 必须小于涨幅上限(%s%%)，否则条件永远不成立",
                            fmt(gmin), fmt(gmax)));
                }
            }
            case "E" -> {
                Double pmin = num(p, "pullback_min");
                Double pmax = num(p, "pullback_max");
                if (pmin != null && pmax != null && pmin >= pmax) {
                    errs.add(String.format("E 策略的回调下限(%s%%) 必须小于回调上限(%s%%)，否则永远不触发",
                            fmt(pmin), fmt(pmax)));
                }
            }
            case "G", "H" -> {
                Double es = num(p, "ema_short");
                Double el = num(p, "ema_long");
                if (es != null && el != null && es >= el) {
                    errs.add(String.format("%s 策略的短EMA周期(%s) 必须小于长EMA周期(%s)",
                            sk, fmt(es), fmt(el)));
                }
            }
            default -> {
                // 其它策略暂无交叉约束
            }
        }
        return errs;
    }

    // ------------------------------------------------------------------
    // 可达性检查：格式合法，但这套参数永远不可能触发
    // ------------------------------------------------------------------
    private static List<String> reachability(String sk, Map<String, Object> p, int leverage) {
        List<String> errs = new ArrayList<>();
        int lev = Math.max(1, leverage);
        Double tp = num(p, "tp_ratio");

        // 纯做空策略：价格归零时保证金收益 = 杠杆 × 100%，这是数学上限
        if (tp != null && ("A".equals(sk) || "B".equals(sk) || "D".equals(sk))) {
            double cap = lev * 100.0;
            if (tp > cap) {
                errs.add(String.format(
                        "%s 是纯做空策略，止盈 %s%% 已超出数学上限 %s%%（%dx 杠杆下价格归零最多赚 %s%%），此目标永远不会达成，请降到 %s 以内",
                        sk, fmt(tp), fmt(cap), lev, fmt(cap), fmt(cap)));
            }
        }

        // C：回撤阈值过高 → 实际等于永不触发
        if ("C".equals(sk)) {
            Double drop = num(p, "drop_threshold");
            if (drop != null && drop > 50) {
                errs.add(String.format(
                        "C 策略回撤阈值 %s%% 需价格腰斩以上才会触发，近乎永不成立，建议 3 ~ 15%%",
                        fmt(drop)));
            }
        }
        return errs;
    }

    // ------------------------------------------------------------------
    // 软提醒：允许保存，但要告诉用户代价
    // ------------------------------------------------------------------
    private static List<String> softWarn(String sk, Map<String, Object> p, int leverage) {
        List<String> warns = new ArrayList<>();
        Double tp = num(p, "tp_ratio");
        Double sl = num(p, "sl_ratio");

        // 盈亏比 < 1 → 需要高胜率才不亏
        if (tp != null && sl != null && sl != 0) {
            double rr = Math.abs(tp / sl);
            if (rr < 1) {
                warns.add(String.format("盈亏比 %.2f < 1，需胜率高于 %.0f%% 才能不亏本",
                        rr, 100.0 / (1 + rr)));
            }
        }

        Double tol = num(p, "tolerance_ratio");
        if (tol != null && tol > 20) {
            warns.add("F 策略触及容差 > 20，已覆盖整个区间，等于取消过滤");
        }

        Double vol = num(p, "vol_min");
        if (vol != null && vol > 200_000_000L) {
            warns.add("24h 成交额门槛 > 2 亿 USDT，多数交易对会被过滤掉");
        }

        if (tp != null && tp > 500
                && !("A".equals(sk) || "B".equals(sk) || "D".equals(sk))) {
            warns.add(String.format("止盈 %s%% 属极端值，需要价格大幅单边运行才能达成", fmt(tp)));
        }

        Double drop = num(p, "drop_threshold");
        if (drop != null && drop > 30 && drop <= 50) {
            warns.add(String.format("回撤阈值 %s%% 偏高，触发机会稀少", fmt(drop)));
        }
        return warns;
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    /** 从参数 Map 取数字，取不到返回 null。 */
    private static Double num(Map<String, Object> p, String key) {
        Object v = p.get(key);
        if (v == null || v instanceof Boolean) {
            return null;
        }
        try {
            return Double.parseDouble(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 数字格式化：整数不带小数点，小数保留至多 4 位并去掉尾随 0。 */
    private static String fmt(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-9) {
            return String.valueOf((long) Math.rint(v));
        }
        String s = String.format("%.4f", v);
        s = s.replaceAll("0+$", "");
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
